package io.github.hypercar.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import io.github.hypercar.headunit.HeadUnitCategory
import io.github.hypercar.headunit.HeadUnitPicker
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.RemoteProfiles
import io.github.hypercar.headunit.displayText
import io.github.hypercar.headunit.profileLanguage
import io.github.hypercar.headunit.englishProfileLanguage
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.components.CarBrandBadge
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import kotlinx.coroutines.launch

@Composable
internal fun HeadUnitPickerScreen(
    connected: Boolean, modifier: Modifier = Modifier,
    onOpenElectricVehicle: (ElectricVehicleProfile) -> Unit, onClose: () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val language = remember(context, configuration) { context.profileLanguage() }
    val searchLanguages = remember(language) { listOf(language, context.englishProfileLanguage()) }
    val scope = rememberCoroutineScope()
    val revision = SettingsRevision.value
    val catalog = remember(revision) { HeadUnitProfiles.catalog() }
    val selectedId = remember(revision) { SettingsStore.headUnitProfileId }
    val target = remember(revision) { SettingsStore.projectionTarget }
    val current = remember(catalog, selectedId) { catalog.select(selectedId) }
    val groups = remember(catalog) { HeadUnitPicker.groups(catalog.profiles) }
    var groupId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var pendingId by rememberSaveable { mutableStateOf<String?>(null) }
    var targetMac by rememberSaveable { mutableStateOf<String?>(null) }
    var targetName by rememberSaveable { mutableStateOf<String?>(null) }
    var keepTarget by rememberSaveable { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var message by remember(language) { mutableStateOf<String?>(null) }
    var selectionError by remember(language) { mutableStateOf<String?>(null) }
    val group = groups.firstOrNull { it.id == groupId }
    val searching = query.isNotBlank()
    val electricVehicles = if (searching) remember(query, searchLanguages) { HeadUnitPicker.electricVehicles(query, searchLanguages) }
        else group?.electricVehicles.orEmpty()
    val showBrowser = searching && remember(query, searchLanguages) {
        HeadUnitPicker.browserMatches(query, searchLanguages)
    }
    val candidates = when {
        searching -> remember(catalog, query, searchLanguages) { HeadUnitPicker.search(catalog.profiles, query, searchLanguages) }
        group != null -> group.profiles
        else -> emptyList()
    }

    fun back() {
        when {
            searching -> query = ""
            groupId != null -> groupId = null
            else -> onClose()
        }
    }

    fun choose(profile: HeadUnitProfile) {
        if (profile.id == selectedId) {
            if (target != ProjectionTarget.CarPlay) HyperCarRepo.setProjectionTarget(context, ProjectionTarget.CarPlay)
            onClose()
            return
        }
        targetMac = SettingsStore.targetCarMac
        targetName = SettingsStore.targetCarName
        keepTarget = true
        selectionError = null
        pendingId = profile.id
    }

    BackHandler { back() }
    Column(
        modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = ::back) { Text(stringResource(R.string.profile_back), color = ElectricCyan) }
            Text(stringResource(R.string.profile_choose), color = TextPrimary, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f))
            TextButton(enabled = !refreshing, onClick = {
                refreshing = true
                message = null
                scope.launch {
                    try {
                        val count = RemoteProfiles.refresh(context)
                        SettingsRevision.bump()
                        message = context.getString(R.string.profile_refresh_done, count)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        message = context.getString(R.string.profile_refresh_failed,
                            failure.message ?: context.getString(R.string.profile_network_unavailable))
                    } finally {
                        refreshing = false
                    }
                }
            }) { Text(stringResource(if (refreshing) R.string.profile_refreshing else R.string.profile_refresh)) }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.profile_search)) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.profile_clear_search))
                    }
                }
            },
            singleLine = true,
        )
        if (message != null) {
            Text(message.orEmpty(), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        val blockedMessage = if (connected) stringResource(R.string.profile_disconnect) else current.blockReason(context)
        key(searching, groupId) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 12.dp + LocalFloatingNavBarClearance.current),
            ) {
                if (blockedMessage != null || (!searching && groupId == null)) {
                    item("current") {
                        GlassPanel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                            val currentLabel = if (target == ProjectionTarget.CarPlay) R.string.profile_current else R.string.profile_saved
                            Text(stringResource(currentLabel, current.displayLabel(context)), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                            if (blockedMessage != null) {
                                Text(blockedMessage, color = AmberWarning, style = MaterialTheme.typography.bodySmall)
                            }
                            if (target != ProjectionTarget.CarPlay) {
                                TextButton(enabled = !connected, onClick = {
                                    HyperCarRepo.setProjectionTarget(context, ProjectionTarget.CarPlay)
                                }) { Text(stringResource(R.string.profile_use_carplay)) }
                            }
                        }
                    }
                }
                if (searching || group != null) {
                    item("heading") { SectionLabel(if (searching) stringResource(R.string.profile_results) else group?.displayLabel(language).orEmpty()) }
                    if (candidates.isEmpty() && electricVehicles.isEmpty() && !showBrowser) {
                        item("empty") {
                            Text(stringResource(R.string.profile_no_matches), color = TextSecondary, modifier = Modifier.padding(8.dp))
                        }
                    }
                    items(candidates, key = { it.id }) { profile ->
                        val (text, detail) = remember(profile.id, language) {
                            val t = profile.displayText(language)
                            val extra = (listOf(t.platformName) + t.vehicleModels)
                                .filterNot { it.isBlank() || t.model.contains(it, ignoreCase = true) }.distinct()
                            t to (listOf(t.model).filter { it.isNotBlank() } + extra).joinToString(" · ")
                        }
                        PickerRow(text.label, detail, profile.badgeKey, text.label,
                            selected = target == ProjectionTarget.CarPlay && profile.id == selectedId,
                            enabled = !connected, notes = text.notes) { choose(profile) }
                    }
                    if (showBrowser) item("target:browser") {
                        BrowserPickerRow(target, connected, onClose)
                    }
                    items(electricVehicles, key = { "electric:${it.id}" }) { profile ->
                        val label = language.text(profile.label)
                        PickerRow(label, language.text(profile.model), profile.id, label,
                            selected = target == profile.target) { onOpenElectricVehicle(profile) }
                    }
                } else {
                    item("heading") { SectionLabel(stringResource(R.string.profile_browse)) }
                    items(groups, key = { it.id }) { entry ->
                        val badge = entry.profiles.firstOrNull()
                        if (entry.id == HeadUnitPicker.BROWSER_BADGE) {
                            BrowserPickerRow(target, connected, onClose)
                        } else if (badge == null) {
                            val label = entry.displayLabel(language)
                            PickerRow(label, entry.electricVehicles.joinToString(" · ") { language.text(it.label) },
                                entry.id, label, selected = entry.electricVehicles.any { it.target == target }) {
                                groupId = entry.id
                            }
                        } else {
                            val detail = remember(entry.id, language) {
                                entry.profiles.take(3).joinToString(" · ") {
                                    val text = it.displayText(language)
                                    if (entry.id == HeadUnitCategory.RECEIVER.key) text.label
                                    else text.platformName.ifBlank { text.model }
                                }
                            }
                            PickerRow(entry.displayLabel(language), detail, badge.badgeKey, badge.displayText(language).label,
                                selected = target == ProjectionTarget.CarPlay &&
                                    entry.profiles.any { it.id == selectedId }) { groupId = entry.id }
                        }
                    }
                }
            }
        }
    }

    pendingId?.let { id ->
        val pending = catalog.select(id)
        val pendingLabel = pending.displayLabel(context)
        val problem = if (connected) stringResource(R.string.profile_disconnect_first)
            else pending.blockReason(context) ?: selectionError
        AlertDialog(
            onDismissRequest = { if (!saving) pendingId = null },
            title = { Text(pendingLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pending.profile?.let { Text(it.displayText(language).notes, color = TextSecondary) }
                    if (targetMac != null) {
                        Column(Modifier.selectableGroup()) {
                            TargetChoice(stringResource(R.string.profile_keep_target, targetName?.ifBlank { null } ?: targetMac.orEmpty()), keepTarget) {
                                keepTarget = true
                            }
                            TargetChoice(stringResource(R.string.profile_clear_target), !keepTarget) { keepTarget = false }
                        }
                    }
                    if (problem != null) Text(problem, color = AmberWarning)
                }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { pendingId = null }) { Text(stringResource(R.string.profile_cancel)) } },
            confirmButton = {
                TextButton(enabled = !connected && !saving && pending.profile != null, onClick = {
                    saving = true
                    scope.launch {
                        try {
                            val result = HyperCarRepo.selectHeadUnitProfile(context, id, targetMac, keepTarget)
                            if (result == null) {
                                if (target != ProjectionTarget.CarPlay)
                                    HyperCarRepo.setProjectionTarget(context, ProjectionTarget.CarPlay)
                                onClose()
                            } else {
                                selectionError = result
                                val currentTarget = SettingsStore.targetCarMac
                                if (targetMac != currentTarget) {
                                    targetMac = currentTarget
                                    targetName = SettingsStore.targetCarName
                                    keepTarget = true
                                }
                            }
                        } finally {
                            saving = false
                        }
                    }
                }) { Text(stringResource(R.string.profile_select)) }
            },
        )
    }
}

@Composable
private fun BrowserPickerRow(target: ProjectionTarget, connected: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.browser_title)
    PickerRow(title, stringResource(R.string.browser_model), HeadUnitPicker.BROWSER_BADGE,
        title, selected = target == ProjectionTarget.Browser, enabled = !connected) {
        if (target != ProjectionTarget.Browser) {
            HyperCarRepo.setProjectionTarget(context, ProjectionTarget.Browser)
        }
        onClose()
    }
}

@Composable
private fun PickerRow(title: String, detail: String, badgeId: String, badgeLabel: String, selected: Boolean,
                      enabled: Boolean = true, notes: String = "", onClick: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CarBrandBadge(badgeId, badgeLabel, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = if (selected) ElectricCyan else TextPrimary)
                if (detail.isNotBlank()) Text(detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                if (notes.isNotBlank()) Text(notes, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            if (selected) Icon(Icons.Rounded.Check, stringResource(R.string.profile_selected), tint = ElectricCyan)
            else Text("›", color = TextSecondary)
        }
    }
}

@Composable
private fun TargetChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
