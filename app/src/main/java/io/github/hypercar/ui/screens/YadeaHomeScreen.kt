package io.github.hypercar.ui.screens

import android.Manifest
import androidx.compose.ui.res.stringResource
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import io.github.hypercar.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.core.LinkState
import io.github.hypercar.net.SpecifierPermissions
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.StartupReadiness
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.yadea.YadeaAp
import io.github.hypercar.yadea.YadeaApCandidate
import io.github.hypercar.yadea.YadeaApScanner
import io.github.hypercar.yadea.YadeaBleDevice
import io.github.hypercar.yadea.YadeaConnectionMode
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.StatusHeroCard
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.yadea.YadeaP2p
import io.github.hypercar.yadea.YadeaP2pPeer
import io.github.hypercar.yadea.YadeaPhonePreview
import io.github.hypercar.yadea.YadeaProjectionService
import io.github.hypercar.yadea.YadeaSessionState
import io.github.hypercar.yadea.YadeaSource
import io.github.hypercar.yadea.matchesYadeaName
import io.github.hypercar.yadea.matchesInstrumentName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

@Composable
internal fun YadeaHomeScreen(startup: StartupReadiness, state: YadeaSessionState) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val host = remember(revision) { SettingsStore.yadea.instrumentIp }
    val source = remember(revision) {
        if (!SettingsStore.carSourceSelected) {
            // 兼容升级前只在雅迪设置中保存过来源的安装。
            SettingsStore.yadea.source
        } else {
            when (SettingsStore.carSource) {
                "car_ui" -> YadeaSource.SelfDraw
                "carwith" -> YadeaSource.CarWith
                "system_carlife" -> YadeaSource.SystemCarLife
                else -> null
            }
        }
    }
    val mode = remember(revision) { SettingsStore.yadea.connectionMode }
    var showScan by remember(mode, source) { mutableStateOf(false) }
    var showApScan by remember(mode, source) { mutableStateOf(false) }
    var allowAutomaticMatch by remember(mode, source) { mutableStateOf(true) }
    var automaticAttempt by remember(mode, source) { mutableStateOf(false) }
    LaunchedEffect(state.link, automaticAttempt) {
        if (!automaticAttempt) return@LaunchedEffect
        when (state.link) {
            is LinkState.Failed -> {
                automaticAttempt = false
                allowAutomaticMatch = false
                showScan = mode == YadeaConnectionMode.P2p
                showApScan = mode == YadeaConnectionMode.Ap
            }
            is LinkState.Connected, LinkState.Stopping, LinkState.Idle -> automaticAttempt = false
            else -> Unit
        }
    }
    val sourceAvailable = when (source) {
        YadeaSource.CarWith -> startup.carWithSourceProvider != null
        YadeaSource.SystemCarLife -> source.installed(context)
        YadeaSource.SelfDraw -> source.installed(context)
        null -> false
    }
    val startBlocked = when {
        source == null -> stringResource(R.string.phone_choose_dashboard_source)
        !sourceAvailable && source == YadeaSource.SelfDraw -> stringResource(R.string.phone_yadea_require_shizuku)
        !sourceAvailable && source == YadeaSource.CarWith -> stringResource(R.string.phone_carwith_unavailable)
        !sourceAvailable -> stringResource(R.string.phone_dashboard_source_unavailable, source.title.localizedStatus())
        mode == YadeaConnectionMode.Manual && !YadeaProjectionService.isValidInstrumentIp(host) ->
            stringResource(R.string.phone_set_dashboard_address)
        mode == YadeaConnectionMode.P2p && !YadeaP2p.supported(context) -> stringResource(R.string.phone_wifi_direct_unsupported)
        !startup.wifiEnabled -> stringResource(R.string.phone_enable_wifi)
        else -> null
    }
    @Composable
    fun ConnectionCard() {
        StatusHeroCard(
            link = state.link,
            autoConnectEnabled = false,
            startEnabled = startBlocked == null,
            startBlockReason = startBlocked,
            profileLabel = stringResource(R.string.phone_yadea_dashboard, mode.label.localizedStatus()),
            badgeKey = ElectricVehicleProfile.Yadea.id,
            idleHint = if (mode == YadeaConnectionMode.Manual) stringResource(R.string.phone_dashboard_connect_on_wifi)
                else stringResource(R.string.phone_yadea_start_vehicle_match),
            connectedLabel = stringResource(R.string.phone_projecting),
            manualRetryHint = stringResource(R.string.phone_dashboard_retry_hint),
            onStartClick = {
                if (source != null && startBlocked == null && !YadeaProjectionService.sessionState.value.active) {
                    allowAutomaticMatch = true
                    when (mode) {
                        YadeaConnectionMode.P2p -> showScan = true
                        YadeaConnectionMode.Ap -> showApScan = true
                        else -> YadeaProjectionService.start(context, source, host = host)
                    }
                }
            },
            onStopClick = YadeaProjectionService::stop,
        )
        if (state.awaitingSystemCarLife) {
            SystemCarLifeSettingsShortcut(enabled = true, showFallback = true, filled = false)
        }
    }

    val showPreview = state.active && state.display != null
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight && showPreview) {
            Row(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    ConnectionCard()
                    Spacer(Modifier.height(LocalFloatingNavBarClearance.current))
                }
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    PreviewPanel(state)
                    YadeaAudioOutputPanel(sectionTitle = stringResource(R.string.phone_yadea_output_device))
                    Spacer(Modifier.height(LocalFloatingNavBarClearance.current))
                }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                ConnectionCard()
                if (showPreview) {
                    PreviewPanel(state)
                    YadeaAudioOutputPanel(sectionTitle = stringResource(R.string.phone_yadea_output_device))
                }
                Spacer(Modifier.height(LocalFloatingNavBarClearance.current))
            }
        }
    }
    if (showScan && source != null && !state.active) {
        P2pScanDialog(allowAutomaticMatch, onDismiss = { showScan = false }, onSelect = { peer, scanner, address, automatic ->
            showScan = false
            YadeaProjectionService.startP2p(context, source, peer, scanner, address)
            automaticAttempt = automatic
        })
    }
    if (showApScan && source != null && !state.active) {
        ApConnectionDialog(allowAutomaticMatch, onDismiss = { showApScan = false }, onSelect = { selection ->
            showApScan = false
            YadeaProjectionService.startAp(
                context, source, selection.ssid, selection.password, selection.bssid, selection.bluetoothAddress,
            )
            automaticAttempt = selection.automatic
        })
    }
}

@Composable
private fun PreviewPanel(state: YadeaSessionState) {
    GlassPanel(modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.phone_phone_navigation_preview), color = TextPrimary, style = MaterialTheme.typography.titleMedium)
        YadeaPhonePreview(modifier = Modifier.padding(vertical = 8.dp))
        Text(stringResource(R.string.phone_navigation_preview_controls), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        state.display?.let {
            Text(stringResource(R.string.phone_dashboard_display_details, it.width, it.height, it.fps, if (it.negotiated) stringResource(R.string.phone_confirmed_by_dashboard) else stringResource(R.string.phone_local_fallback)),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        state.requestedSize?.let { (width, height) ->
            val actual = state.sourceSize?.let { "${it.first} × ${it.second}" } ?: stringResource(R.string.phone_awaiting_source_confirmation)
            Text(stringResource(R.string.phone_requested_actual, width, height, actual),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private sealed interface ScanError {
    data object Permission : ScanError
    data class Failure(val detail: String?) : ScanError
}

@Composable
private fun P2pScanDialog(
    allowAutomaticMatch: Boolean,
    onDismiss: () -> Unit,
    onSelect: (YadeaP2pPeer, YadeaP2p, bluetoothAddress: String?, automatic: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permissions = remember { YadeaP2p.permissions() }
    var peers by remember { mutableStateOf<List<YadeaP2pPeer>>(emptyList()) }
    val filterNames = remember(SettingsRevision.value) { SettingsStore.yadea.filterInstrumentNames }
    val visiblePeers = if (filterNames) peers.filter { matchesYadeaName(it.name) } else peers
    var scanning by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<ScanError?>(null) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    val scanner = remember(context) { YadeaP2p(context) }
    var handedOff by remember(scanner) { mutableStateOf(false) }
    var bluetoothGranted by remember { mutableStateOf(hasBluetoothConnect(context)) }
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        bluetoothGranted = hasBluetoothConnect(context)
    }
    val vehicle = connectedYadeaVehicle(bluetoothGranted)
    val saved = vehicle?.let { SettingsStore.yadea.rememberedTarget(YadeaConnectionMode.P2p, it.address) }
    val rememberedPeer = peers.singleOrNull { saved?.matches(it.name, it.address) == true }
    val recommendedPeer = rememberedPeer?.takeIf { it in visiblePeers }
        ?: visiblePeers.singleOrNull { vehicle?.matchesInstrumentName(it.name) == true }

    fun connect(peer: YadeaP2pPeer, automatic: Boolean) {
        if (selecting) return
        selecting = true
        val address = vehicle?.address
        scanner.finishScanForConnection()
        scope.launch {
            scanJob?.cancelAndJoin()
            handedOff = true
            onSelect(peer, scanner, address, automatic)
        }
    }

    LaunchedEffect(rememberedPeer, scanning) {
        if (allowAutomaticMatch && scanning && rememberedPeer != null) connect(rememberedPeer, automatic = true)
    }

    fun startScan() {
        if (scanning || selecting) return
        peers = emptyList()
        error = null
        scanning = true
        scanJob = scope.launch {
            try {
                if (!HyperCarRepo.registerYadeaScanner(scanner)) return@launch
                scanner.discover { peers = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = ScanError.Failure(failure.localizedMessage)
            } finally {
                scanning = false
            }
        }
    }
    fun permissionGranted() = permissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (permissionGranted()) startScan()
        else error = ScanError.Permission
    }
    fun requestScan() {
        if (permissionGranted()) startScan()
        else permissionLauncher.launch(permissions)
    }
    LaunchedEffect(Unit) { requestScan() }
    DisposableEffect(scanner) {
        onDispose {
            scanJob?.cancel()
            if (!handedOff) scanner.close()
        }
    }

    AlertDialog(
        onDismissRequest = { if (!selecting) onDismiss() },
        title = { Text(stringResource(R.string.phone_scan_for_yadea_dashboards)) },
        text = {
            Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                InstrumentNameFilter(filterNames, enabled = !selecting)
                if (!allowAutomaticMatch) Text(stringResource(R.string.phone_yadea_match_failed))
                VehicleForMatching(vehicle, bluetoothGranted, enabled = !selecting) {
                    bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
                val errorText = when (val issue = error) {
                    ScanError.Permission -> stringResource(R.string.phone_dashboard_scan_permission)
                    is ScanError.Failure -> issue.detail?.localizedStatus() ?: stringResource(R.string.phone_scan_failed_try_again)
                    null -> null
                }
                Text(errorText ?: when {
                    selecting -> stringResource(R.string.phone_connecting_to_the_selected_dashboard)
                    scanning -> stringResource(R.string.phone_dashboard_scanning)
                    visiblePeers.isEmpty() -> if (filterNames) stringResource(R.string.phone_yadea_no_named_devices)
                        else stringResource(R.string.phone_dashboard_scan_empty)
                    else -> stringResource(R.string.phone_select_a_dashboard_to_connect)
                })
                visiblePeers.sortedByDescending { it == recommendedPeer }.forEach { peer ->
                    TextButton(enabled = !selecting, onClick = { connect(peer, automatic = false) },
                        modifier = Modifier.fillMaxWidth()) {
                        val name = peer.name.ifBlank { stringResource(R.string.phone_unnamed_device) }
                        val label = if (peer == recommendedPeer) stringResource(R.string.phone_yadea_confirm_connect, name) else name
                        Text("$label · ${peer.address}")
                    }
                }
            }
        },
        dismissButton = { TextButton(enabled = !selecting, onClick = onDismiss) { Text(stringResource(R.string.phone_cancel)) } },
        confirmButton = { TextButton(enabled = !scanning && !selecting, onClick = ::requestScan) { Text(stringResource(R.string.phone_scan_again)) } },
    )
}

@Composable
private fun ApConnectionDialog(
    allowAutomaticMatch: Boolean,
    onDismiss: () -> Unit,
    onSelect: (ApSelection) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bluetoothGranted by remember { mutableStateOf(hasBluetoothConnect(context)) }
    var bonded by remember { mutableStateOf(YadeaAp.bondedDevices(context)) }
    var candidates by remember { mutableStateOf<List<YadeaApCandidate>>(emptyList()) }
    val filterNames = remember(SettingsRevision.value) { SettingsStore.yadea.filterInstrumentNames }
    val visibleCandidates = if (filterNames) candidates.filter { matchesYadeaName(it.ssid) } else candidates
    var scanStarted by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<ApSelection?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var showLocationSettings by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    val scanner = remember(context) { YadeaApScanner(context) }
    val vehicle = connectedYadeaVehicle(bluetoothGranted)
    val profile = vehicle?.let { YadeaAp.profileFromBleMac(it.address) }
    val saved = vehicle?.let { SettingsStore.yadea.rememberedTarget(YadeaConnectionMode.Ap, it.address) }
    val canScan = YadeaAp.scanBlockReason(context) == null
    val savedProfile = profile?.takeIf { saved?.address == null && saved?.name == it.ssid }
    val recommended = visibleCandidates.singleOrNull { saved?.matches(it.ssid, it.bssid) == true }
        ?: visibleCandidates.singleOrNull { vehicle?.matchesInstrumentName(it.ssid) == true }
        ?: visibleCandidates.singleOrNull { it.ssid.equals(profile?.ssid, ignoreCase = true) }

    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        bluetoothGranted = hasBluetoothConnect(context)
        bonded = YadeaAp.bondedDevices(context)
    }

    fun startScan() {
        if (scanning || pending != null) return
        val blocked = YadeaAp.scanBlockReason(context)
        showLocationSettings = YadeaAp.hasScanPermission(context) && !YadeaAp.isLocationEnabled(context)
        scanError = blocked
        if (blocked != null) return
        candidates = emptyList()
        scanStarted = true
        scanning = true
        scanJob = scope.launch {
            try {
                scanner.discover { candidates = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                scanError = failure.localizedMessage ?: context.getString(R.string.phone_scan_failed_try_again)
                showLocationSettings = YadeaAp.hasScanPermission(context) && !YadeaAp.isLocationEnabled(context)
            } finally {
                scanning = false
            }
        }
    }

    val scanPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startScan()
    }

    fun requestScan() {
        if (YadeaAp.hasScanPermission(context)) {
            startScan()
        } else {
            scanPermissionLauncher.launch(YadeaAp.scanPermissions())
        }
    }

    fun connect(selection: ApSelection) {
        connectionError = SpecifierPermissions.degradeBlockReason(context)
        if (connectionError == null) {
            scanJob?.cancel()
            onSelect(selection)
        }
    }
    val connectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val selection = pending
        pending = null
        if (selection != null) connect(selection)
    }
    fun select(selection: ApSelection) {
        if (SpecifierPermissions.isGranted(context)) {
            connect(selection)
        } else {
            pending = selection
            val required = SpecifierPermissions.requiredPermissions()
            connectionLauncher.launch(
                if (Manifest.permission.ACCESS_FINE_LOCATION in required) YadeaAp.scanPermissions() else required,
            )
        }
    }

    LaunchedEffect(vehicle, saved) {
        if (vehicle == null || pending != null) return@LaunchedEffect
        if (allowAutomaticMatch && saved != null && SpecifierPermissions.isReady(context)) {
            val password = saved.address?.let { YadeaAp.passwordFromAp(saved.name, it) }
                ?: savedProfile?.password
            if (password != null) {
                connect(ApSelection(saved.name, password, saved.address, vehicle.address, automatic = true))
                return@LaunchedEffect
            }
        }
        if (!scanStarted && canScan) startScan()
    }

    LaunchedEffect(savedProfile, scanning, scanError, candidates) {
        if (!allowAutomaticMatch || savedProfile == null || scanning || scanError != null || pending != null ||
            !SpecifierPermissions.isReady(context)
        ) return@LaunchedEffect
        val candidate = candidates.singleOrNull { it.ssid == savedProfile.ssid } ?: return@LaunchedEffect
        connect(ApSelection(candidate.ssid, savedProfile.password, candidate.bssid, vehicle.address, automatic = true))
    }

    AlertDialog(
        onDismissRequest = { if (pending == null) onDismiss() },
        title = { Text(stringResource(R.string.phone_yadea_connect_ap)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                InstrumentNameFilter(filterNames, enabled = pending == null)
                if (!allowAutomaticMatch) Text(stringResource(R.string.phone_yadea_match_failed))
                VehicleForMatching(vehicle, bluetoothGranted, enabled = pending == null) {
                    bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
                connectionError?.let {
                    Text(it.localizedStatus(), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    if (!showLocationSettings && !SpecifierPermissions.isLocationEnabled(context)) {
                        TextButton(onClick = { AppPermissions.openLocationSettings(context) }) { Text(stringResource(R.string.phone_yadea_open_location_settings)) }
                    }
                }
                Text(stringResource(R.string.phone_yadea_scan_results), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                val scanStatus = scanError ?: when {
                    scanning -> stringResource(R.string.phone_yadea_scanning_ap)
                    !scanStarted -> stringResource(R.string.phone_yadea_scan_ap_help)
                    visibleCandidates.isEmpty() -> if (filterNames) stringResource(R.string.phone_yadea_no_named_ap) else stringResource(R.string.phone_yadea_no_ap)
                    else -> null
                }
                scanStatus?.let { Text(it.localizedStatus(), color = TextSecondary, style = MaterialTheme.typography.bodySmall) }
                if (showLocationSettings) {
                    TextButton(onClick = { AppPermissions.openLocationSettings(context) }) { Text(stringResource(R.string.phone_yadea_open_location_settings)) }
                }
                visibleCandidates.sortedByDescending { it == recommended }.forEach { candidate ->
                    TextButton(
                        enabled = pending == null,
                        onClick = {
                            select(ApSelection(candidate.ssid, candidate.password, candidate.bssid, vehicle?.address))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val label = if (candidate == recommended) stringResource(R.string.phone_yadea_confirm_connect, candidate.ssid) else candidate.ssid
                        Text("$label · ${candidate.rssi} dBm")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.phone_yadea_paired_devices), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                if (bluetoothGranted && bonded.isEmpty()) {
                    Text(stringResource(R.string.phone_yadea_no_paired_devices), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
                bonded.sortedByDescending { it.address == vehicle?.address }.forEach { device ->
                    TextButton(enabled = pending == null, onClick = {
                        val profile = YadeaAp.profileFromBleMac(device.address)
                        if (profile == null) {
                            connectionError = context.getString(R.string.phone_yadea_bad_vehicle_address)
                        } else {
                            select(ApSelection(profile.ssid, profile.password, null, device.address))
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        val label = if (device.address == vehicle?.address) stringResource(R.string.phone_yadea_confirm_connect, device.label) else device.label
                        Text("$label · ${device.address}")
                    }
                }
            }
        },
        dismissButton = { TextButton(enabled = pending == null, onClick = onDismiss) { Text(stringResource(R.string.phone_cancel)) } },
        confirmButton = {
            TextButton(enabled = !scanning && pending == null, onClick = ::requestScan) {
                Text(if (scanStarted) stringResource(R.string.phone_scan_again) else stringResource(R.string.phone_yadea_scan_hotspots))
            }
        },
    )
}

private data class ApSelection(
    val ssid: String,
    val password: String,
    val bssid: String?,
    val bluetoothAddress: String? = null,
    val automatic: Boolean = false,
)

@Composable
private fun connectedYadeaVehicle(bluetoothGranted: Boolean): YadeaBleDevice? {
    val context = LocalContext.current
    var vehicle by remember(context, bluetoothGranted) { mutableStateOf<YadeaBleDevice?>(null) }
    LaunchedEffect(context, bluetoothGranted) {
        vehicle = if (bluetoothGranted) {
            YadeaAp.connectedBondedDevices(context).singleOrNull()
        } else {
            null
        }
    }
    return vehicle
}

private fun hasBluetoothConnect(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

@Composable
private fun VehicleForMatching(
    vehicle: YadeaBleDevice?,
    bluetoothGranted: Boolean,
    enabled: Boolean,
    onRequestBluetooth: () -> Unit,
) {
    if (!bluetoothGranted) {
        TextButton(enabled = enabled, onClick = onRequestBluetooth) { Text(stringResource(R.string.phone_yadea_grant_bluetooth)) }
    } else if (vehicle != null) {
        Text(
            stringResource(R.string.phone_yadea_current_vehicle, vehicle.label),
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun InstrumentNameFilter(checked: Boolean, enabled: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = {
                SettingsStore.yadea.filterInstrumentNames = it
                SettingsRevision.bump()
            },
        ).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.phone_yadea_filter_names), modifier = Modifier.weight(1f))
        GlassSwitch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
