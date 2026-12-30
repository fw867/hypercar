package io.github.hypercar.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.hypercar.R
import io.github.hypercar.carui.*
import io.github.hypercar.session.AsyncLogcat
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.theme.*
import kotlinx.coroutines.CancellationException
import android.widget.Toast

// Keep the exact file being exported if Android reclaims the activity in DocumentsUI.
private val shareSaver = Saver<InstalledTheme?, String>(
    save = { it?.json },
    restore = { json -> runCatching {
        val pack = ThemeFormat.parse(json.toByteArray())
        InstalledTheme(pack, json, source = ThemeSource.UNKNOWN)
    }.getOrNull() },
)

@Composable
private fun DesktopPack.summary() = when (id) {
    style.id -> stringResource(style.description)
    "classic_split" -> stringResource(R.string.theme_classic_split_info)
    "aurora" -> stringResource(R.string.theme_aurora_info)
    "lagoon" -> stringResource(R.string.theme_lagoon_info)
    "gt" -> stringResource(R.string.theme_gt_info)
    "gt_vertical" -> stringResource(R.string.theme_gt_vertical_info)
    else -> description
}

@Composable
internal fun ThemeGallery(current: DesktopPack?, style: DesktopStyle, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val shelf by ThemeLibrary.shelf.collectAsState()
    val offers = remember(shelf) { shelf.offers() }
    val selection = DesktopSelection(style, current)
    var portrait by rememberSaveable { mutableStateOf(current?.supportsPortrait == true) }
    // Keep the exact preview and action together, even when the catalog refreshes.
    var opened by remember { mutableStateOf<ThemeOffer?>(null) }
    val detail = opened
    var showImport by rememberSaveable { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var sharing by rememberSaveable(stateSaver = shareSaver) { mutableStateOf<InstalledTheme?>(null) }
    var removal by remember { mutableStateOf<InstalledTheme?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val landscapeState = rememberLazyGridState()
    val portraitState = rememberLazyGridState()
    var refresh by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(true) }
    var offline by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<ThemeOffer?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) {
        refreshing = true
        try {
            ThemeLibrary.refresh(context)
            offline = false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            AsyncLogcat.w("ThemeStore", "在线目录刷新失败", error)
            offline = true
        } finally {
            refreshing = false
        }
    }
    LaunchedEffect(pending) {
        val requested = pending ?: return@LaunchedEffect
        try {
            if (importing) ThemeLibrary.importTheme(context, requireNotNull(requested.installed))
            else ThemeLibrary.download(context, requireNotNull(requested.download))
            // Do not convert the download button under the user's finger into Apply.
            if (opened === requested && pending === requested) {
                opened = null
                importing = false
                portrait = requested.pack.supportsPortrait
                Toast.makeText(context, R.string.theme_saved_local, Toast.LENGTH_SHORT).show()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!importing) AsyncLogcat.w("ThemeStore", "在线主题下载失败", error)
            if (opened === requested && pending === requested) failed = true
        } finally {
            if (pending === requested) pending = null
        }
    }
    LaunchedEffect(deleting) {
        if (!deleting) return@LaunchedEffect
        val theme = requireNotNull(removal)
        try {
            ThemeLibrary.remove(context, theme)
            if (opened?.installed === theme) opened = null
            Toast.makeText(context, R.string.theme_deleted, Toast.LENGTH_SHORT).show()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Toast.makeText(context, R.string.theme_delete_failed, Toast.LENGTH_SHORT).show()
        } finally {
            deleting = false
            removal = null
        }
    }

    fun search(text: String) {
        query = text.take(80)
        landscapeState.requestScrollToItem(0)
        portraitState.requestScrollToItem(0)
    }
    fun back() {
        when {
            opened != null -> { opened = null; pending = null; failed = false; importing = false }
            searching -> { searching = false; search("") }
            else -> close()
        }
    }
    if (showImport) ImportThemeDialog(close = { showImport = false }) {
        showImport = false
        importing = true
        opened = ThemeOffer(it, null)
    }

    // The library may still be loading after process recreation. Update just
    // the title when it arrives, preserving the export and QR snapshot.
    sharing?.let { ShareThemeDialog(it, shelf.sourceOf(it)) { sharing = null } }
    if (reset) AlertDialog(onDismissRequest = { reset = false },
        title = { Text(stringResource(R.string.theme_reset_confirm)) },
        confirmButton = { TextButton(onClick = {
            CarUiSettings.updateDesktopStyle(DesktopStyle.LIQUID)
            close()
        }) { Text(stringResource(R.string.car_style_reset)) } },
        dismissButton = { TextButton(onClick = { reset = false }) { Text(stringResource(R.string.theme_cancel_action)) } })
    Dialog(onDismissRequest = ::back, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val background = Brush.verticalGradient(listOf(ElectricCyan.copy(.075f), DeepSpace), endY = 640f)
        Box(Modifier.fillMaxSize().background(DeepSpace).background(background).safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 840.dp).fillMaxSize().padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = ::back) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.car_back), tint = TextPrimary)
                    }
                    if (searching && detail == null) {
                        val focus = remember { FocusRequester() }
                        OutlinedTextField(value = query, onValueChange = ::search, singleLine = true,
                            modifier = Modifier.weight(1f).focusRequester(focus), shape = RoundedCornerShape(22.dp),
                            placeholder = { Text(stringResource(R.string.theme_browse_search), maxLines = 1,
                                overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { IconButton(onClick = { if (query.isEmpty()) back() else search("") }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.car_close))
                            } })
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    } else {
                        Text(stringResource(if (detail == null) R.string.car_theme_store else R.string.theme_detail),
                            Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                        if (detail == null) {
                            IconButton(onClick = { showImport = true }) {
                                Icon(Icons.Rounded.FileOpen, stringResource(R.string.theme_import_title), tint = TextPrimary)
                            }
                            IconButton(onClick = { searching = true }) {
                                Icon(Icons.Rounded.Search, stringResource(R.string.theme_browse_search), tint = TextPrimary)
                            }
                            IconButton(onClick = { refresh++ }, enabled = !refreshing) {
                                if (refreshing) CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp, color = ElectricCyan)
                                else Icon(Icons.Rounded.Refresh, stringResource(R.string.theme_online), tint = TextPrimary)
                            }
                        } else if (!importing && detail.shareable != null) {
                            detail.removable?.let { local ->
                                IconButton(onClick = { if (opened === detail) removal = local },
                                    enabled = pending == null && !deleting) {
                                    Icon(Icons.Rounded.Delete, stringResource(R.string.theme_delete),
                                        tint = MaterialTheme.colorScheme.error)
                                }
                            }
                            IconButton(onClick = { if (opened === detail) sharing = detail.shareable }) {
                                Icon(Icons.Rounded.Share, stringResource(R.string.theme_share), tint = TextPrimary)
                            }
                        }
                    }
                }
                if (detail != null) {
                    ThemeDetails(detail, selection.matches(detail.pack), importing, pending != null, failed, switchVersion = {
                        if (opened === detail && pending == null) {
                            failed = false
                            opened = detail.copy(previewInstalled = !detail.previewInstalled)
                        }
                    }) {
                        if (opened !== detail || pending != null) return@ThemeDetails
                        if (importing || detail.download != null) {
                            failed = false
                            pending = detail
                        } else detail.installed?.let {
                            if (CarUiSettings.applyTheme(it)) close() else back()
                        }
                    }
                } else {
                    val term = query.trim()
                    val matches = if (term.isEmpty()) offers else offers.filter { it.matches(term, it.pack.storeTitle(it.source)) }
                    val tall = matches.count { it.pack.supportsPortrait }
                    val shown = matches.filter { it.pack.supportsPortrait == portrait }
                    AdaptiveChoiceGroup(
                        listOf(false to stringResource(R.string.theme_landscape, matches.size - tall),
                            true to stringResource(R.string.theme_portrait, tall)),
                        selected = portrait, onSelect = { portrait = it })
                    if (offline) Text(stringResource(R.string.theme_offline), color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                    val grid = if (portrait) portraitState else landscapeState
                    if (shown.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(stringResource(if (term.isEmpty()) R.string.theme_no_category else R.string.theme_no_results),
                                style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                        }
                    } else {
                        val single = shown.size == 1
                        LazyVerticalGrid(columns = if (single) GridCells.Fixed(1) else GridCells.Adaptive(138.dp),
                            state = grid, modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            items(shown, key = { it.pack.id }) { offer ->
                                Box(contentAlignment = Alignment.TopCenter) {
                                    ThemeTile(offer, selection.matches(offer.pack), single) { opened = offer }
                                }
                            }
                        }
                    }
                    if (!searching) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.theme_selected_name, current?.let { it.storeTitle(shelf.sourceOf(it)) + " · v" + it.version }
                                ?: stringResource(style.label)),
                                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TextSecondary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { reset = true }) {
                                Text(stringResource(R.string.car_style_reset))
                            }
                        }
                    }
                }
            }
        }
    }
    removal?.let { theme ->
        AlertDialog(onDismissRequest = { if (!deleting) removal = null },
            title = { Text(stringResource(R.string.theme_delete_confirm, theme.pack.name)) },
            text = { Text(stringResource(if (current?.id == theme.pack.id) R.string.theme_delete_selected
                else R.string.theme_delete_hint)) },
            confirmButton = {
                TextButton(enabled = !deleting, onClick = { deleting = true }) {
                    Text(stringResource(R.string.theme_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = { removal = null }) {
                    Text(stringResource(R.string.theme_cancel_action))
                }
            })
    }
}

@Composable
private fun ThemeSourceLabel(source: ThemeSource, modifier: Modifier = Modifier) {
    val label = when (source) {
        ThemeSource.BUNDLED -> R.string.theme_source_bundled
        ThemeSource.STORE -> R.string.theme_source_store
        ThemeSource.IMPORTED -> R.string.theme_source_imported
        ThemeSource.UNKNOWN -> R.string.theme_source_unknown
    }
    Text(stringResource(label), modifier.background(ElectricCyan.copy(.09f), RoundedCornerShape(6.dp))
        .padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = ElectricCyan)
}

@Composable
private fun ThemeTile(offer: ThemeOffer, active: Boolean, single: Boolean, open: () -> Unit) {
    val pack = offer.pack
    val shape = RoundedCornerShape(20.dp)
    val rim = if (active) ElectricCyan else StrokeGlass.copy(.6f)
    val size = if (single) Modifier.widthIn(max = if (pack.supportsPortrait) 216.dp else 400.dp) else Modifier
    Column(size.fillMaxWidth().clip(shape).background(PanelGlass)
        .border(if (active) 1.5.dp else 1.dp, rim, shape)
        .clickable(role = Role.Button, onClick = open).padding(9.dp)) {
        DesktopPreview(pack, LocalAppPalette.current.dark, compact = true)
        Text(pack.storeTitle(offer.source), Modifier.padding(top = 9.dp, start = 3.dp),
            style = MaterialTheme.typography.titleSmall, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(pack.author, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(4.dp))
            val status = when {
                pack.legacy -> R.string.theme_legacy
                active -> R.string.car_style_current
                offer.installed == null -> R.string.theme_download
                offer.download != null -> R.string.theme_upgrade
                else -> R.string.theme_installed
            }
            if (active) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(14.dp), tint = ElectricCyan)
            Text(stringResource(status), Modifier.padding(start = 2.dp), color = if (status == R.string.theme_installed)
                TextSecondary else ElectricCyan, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
        ThemeSourceLabel(offer.source, Modifier.padding(start = 3.dp))
    }
}

@Composable
private fun ColumnScope.ThemeDetails(offer: ThemeOffer, active: Boolean, importing: Boolean, downloading: Boolean,
    failed: Boolean, switchVersion: () -> Unit, action: () -> Unit) {
    val pack = offer.pack
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ThemeSourceLabel(offer.source)
        Text(pack.storeTitle(offer.source), style = MaterialTheme.typography.headlineSmall, color = TextPrimary)
        Text("${pack.author}   ·   v${pack.version}   ·   ${offer.size} B",
            style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        if (offer.download != null && offer.installed?.pack?.legacy == true) {
            Text(stringResource(R.string.theme_legacy_update), color = ElectricCyan)
        }
        if (offer.installed != null && offer.listing != null) {
            TextButton(onClick = switchVersion, enabled = !downloading) {
                Text(if (offer.previewInstalled) stringResource(R.string.theme_view_update, offer.listing.pack.version)
                    else stringResource(R.string.theme_view_local, offer.installed.pack.version))
            }
        }
        Text(if (offer.source == ThemeSource.BUNDLED) pack.summary() else pack.description,
            style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
        if (offer.source == ThemeSource.IMPORTED || offer.source == ThemeSource.UNKNOWN) {
            Text(stringResource(R.string.theme_import_tip, pack.id), color = ElectricCyan,
                style = MaterialTheme.typography.labelLarge)
        }
        Text(stringResource(when {
            DesktopSelection(pack.style, pack).fixed -> R.string.theme_layout_fixed
            pack.widgets.isEmpty() -> R.string.theme_layout_stock
            else -> R.string.theme_layout_custom
        }), color = ElectricCyan, style = MaterialTheme.typography.bodySmall)
        if (pack.simplifiedEffects) {
            Text(stringResource(R.string.theme_simplified_effects), color = TextSecondary,
                style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider(color = StrokeGlass)
        if (pack.legacy) Text(stringResource(R.string.theme_legacy_hint), color = ElectricCyan)
        Text(stringResource(R.string.theme_preview_only), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        var scene by remember(pack) { mutableStateOf(ThemeScene.HOME) }
        val showScenes = remember(pack) { !pack.legacy && pack.hasPreviewLayout() }
        if (showScenes) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in ThemeScene.entries) {
                    if (option == ThemeScene.MENU && pack.page == null) continue
                    FilterChip(selected = scene == option, onClick = { scene = option },
                        label = { Text(stringResource(option.label)) })
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (pack.supportsPortrait || maxWidth >= 620.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (night in listOf(false, true)) LabeledPreview(offer, night, Modifier.weight(1f), scene)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (night in listOf(false, true)) LabeledPreview(offer, night, Modifier.fillMaxWidth(), scene)
                }
            }
        }
    }
    if (failed) Text(stringResource(if (importing) R.string.theme_import_conflict else R.string.theme_failed),
        color = MaterialTheme.colorScheme.error)
    Text(stringResource(R.string.theme_reconnect), color = TextSecondary, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
    Button(onClick = action, enabled = !pack.legacy && !downloading && (importing || !active),
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).heightIn(min = 48.dp)) {
        Text(stringResource(when {
            pack.legacy -> R.string.theme_legacy
            importing -> R.string.theme_import_save
            downloading -> R.string.theme_progress
            active -> R.string.car_style_current
            offer.installed == null -> R.string.theme_download
            offer.download != null -> R.string.theme_upgrade
            else -> R.string.theme_save_selection
        }))
    }
}

@Composable
private fun LabeledPreview(offer: ThemeOffer, night: Boolean, modifier: Modifier, scene: ThemeScene) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DesktopPreview(offer.pack, night, offer.installed?.assets.orEmpty(), scene = scene)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(if (night) Icons.Rounded.DarkMode else Icons.Rounded.LightMode, null,
                Modifier.size(15.dp), tint = TextSecondary)
            Text(stringResource(if (night) R.string.theme_preview_night else R.string.theme_preview_day),
                style = MaterialTheme.typography.labelMedium, color = TextSecondary)
        }
    }
}
