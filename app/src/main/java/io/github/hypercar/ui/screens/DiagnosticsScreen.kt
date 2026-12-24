package io.github.hypercar.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.iap2.MfiCertificateExports
import io.github.hypercar.session.DiagnosticLogSeverity
import io.github.hypercar.session.GitHubFeedback
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.GlassSwitch
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.ui.components.StatusDot
import io.github.hypercar.ui.components.liquidSurface
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.MonoLogLine
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LogFilter { ALL, ERROR, WARN }

private data class IndexedLogEntry(
    val id: Long,
    val raw: String,
    val timestamp: String?,
    val parsed: ParsedLogLine,
)

/**
 * 诊断页：液态玻璃调试终端（最新在上）+ 关键词搜索 + 级别筛选 + 点击展开/长按复制 + 导出与一键反馈。
 */
@Composable
fun DiagnosticsScreen(
    logs: List<String>,
    lastLogId: Long,
    recording: Boolean,
    lastExportPath: String?,
    onToggleRecording: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onExport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(toast) {
        if (toast != null) {
            kotlinx.coroutines.delay(2_000)
            toast = null
        }
    }

    // 按日志 id 增量缓存解析结果，每条日志仅执行一次正则，避免高频刷日志时主线程重复全表解析
    val parseCache = remember { HashMap<Long, IndexedLogEntry>() }
    val parsedEntries = remember(logs, lastLogId) {
        if (logs.isEmpty()) {
            parseCache.clear()
            emptyList()
        } else {
            val minId = lastLogId - logs.size + 1
            if (parseCache.size > logs.size * 2) {
                parseCache.keys.removeAll { it < minId || it > lastLogId }
            }
            List(logs.size) { index ->
                val id = lastLogId - index
                val raw = logs[logs.lastIndex - index]
                val cached = parseCache[id]
                if (cached != null && cached.raw == raw) {
                    cached
                } else {
                    val prefix = TimestampPrefixRegex.find(raw)
                    val ts = prefix?.groupValues?.get(1)
                    val body = if (prefix == null) raw else raw.substring(prefix.range.last + 1)
                    IndexedLogEntry(
                        id = id,
                        raw = raw,
                        timestamp = ts,
                        parsed = parseLogLine(body),
                    ).also { parseCache[id] = it }
                }
            }
        }
    }
    val (errorCount, warnCount) = remember(parsedEntries) {
        var errs = 0
        var warns = 0
        for (entry in parsedEntries) {
            when (entry.parsed.level) {
                'E' -> errs++
                'W' -> warns++
            }
        }
        errs to warns
    }
    val trimmedQuery = query.trim()
    val visibleEntries = remember(parsedEntries, filter, trimmedQuery) {
        if (filter == LogFilter.ALL && trimmedQuery.isEmpty()) parsedEntries
        else parsedEntries.filter { entry ->
            val levelOk = when (filter) {
                LogFilter.ALL -> true
                LogFilter.ERROR -> entry.parsed.level == 'E'
                LogFilter.WARN -> entry.parsed.level == 'W'
            }
            levelOk && (trimmedQuery.isEmpty() || entry.raw.contains(trimmedQuery, ignoreCase = true))
        }
    }
    val filtering = filter != LogFilter.ALL || trimmedQuery.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = LocalFloatingNavBarClearance.current,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ControlCard(
            totalCount = logs.size,
            visibleCount = visibleEntries.size,
            filtering = filtering,
            recording = recording,
            lastExportPath = lastExportPath,
            onToggleRecording = onToggleRecording,
            onClearLogs = onClearLogs,
            onCopy = {
                val targetLogs = if (filtering) visibleEntries.asReversed().map { it.raw } else logs
                if (targetLogs.isNotEmpty()) {
                    clipboard.setText(AnnotatedString(targetLogs.joinToString("\n")))
                }
                toast = context.getString(R.string.phone_copied_log_lines, targetLogs.size)
            },
            onExport = onExport,
            onCopyPath = {
                clipboard.setText(AnnotatedString(lastExportPath.orEmpty()))
                toast = context.getString(R.string.phone_path_copied)
            },
            onFeedback = { toast = it },
        )

        SearchAndFilterBar(
            query = query,
            onQueryChange = { query = it },
            filter = filter,
            onFilterChange = { filter = it },
            errorCount = errorCount,
            warnCount = warnCount,
        )

        LogConsoleCard(
            entries = visibleEntries,
            hasAnyLogs = logs.isNotEmpty(),
            lastLogId = lastLogId,
            toast = toast,
            onCopyLine = { line ->
                clipboard.setText(AnnotatedString(line))
                toast = context.getString(R.string.phone_log_line_copied)
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }
}

/* ---------- 顶部整合控制卡 ---------- */

@Composable
private fun ControlCard(
    totalCount: Int,
    visibleCount: Int,
    filtering: Boolean,
    recording: Boolean,
    lastExportPath: String?,
    onToggleRecording: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onCopy: () -> Unit,
    onExport: () -> Unit,
    onCopyPath: () -> Unit,
    onFeedback: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var feedbackBusy by remember { mutableStateOf(false) }
    var certificates by remember { mutableStateOf(emptyList<MfiCertificateExports.Sample>()) }

    if (certificates.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { certificates = emptyList() },
            title = { Text(stringResource(R.string.phone_export_cert_title)) },
            text = { Text(stringResource(R.string.phone_export_cert_hint, certificates.size, SUPPORT_EMAIL)) },
            confirmButton = {
                TextButton(onClick = {
                    HyperCarRepo.exportLogs(certificates)
                    certificates = emptyList()
                }) { Text(stringResource(R.string.phone_export_cert_include)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    certificates = emptyList()
                    onExport()
                }) { Text(stringResource(R.string.phone_export_cert_skip)) }
            },
        )
    }

    GlassPanel(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
        // 第一行：状态点 + 标题 + 条数状态 + 统一风格开关
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = recording, role = Role.Switch, onValueChange = onToggleRecording),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatusDot(color = if (recording) MintGreen else AmberWarning, dotSize = 10.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.phone_diagnostic_log),
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusLabel = stringResource(if (recording) R.string.phone_recording else R.string.phone_paused)
                val countText = if (filtering) {
                    "$visibleCount / ${stringResource(R.string.phone_entries, totalCount, statusLabel)}"
                } else {
                    stringResource(R.string.phone_entries, totalCount, statusLabel)
                }
                Text(
                    text = countText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (recording) TextSecondary else AmberWarning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            GlassSwitch(
                checked = recording,
                onCheckedChange = null,
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // 第二行：四等分操作胶囊（窄屏与英文下收紧间距与字号避免截断）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val actionStyle = MaterialTheme.typography.labelMedium
            CapsuleButton(
                text = stringResource(R.string.phone_copy),
                onClick = onCopy,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                filled = false,
                contentColor = TextPrimary,
                borderColor = StrokeGlass,
                horizontalPadding = 4.dp,
                textStyle = actionStyle,
            )
            CapsuleButton(
                text = stringResource(R.string.phone_export),
                onClick = {
                    certificates = MfiCertificateExports.current.snapshot()
                    if (certificates.isEmpty()) onExport()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                filled = false,
                contentColor = ElectricCyan,
                borderColor = ElectricCyan.copy(alpha = 0.5f),
                horizontalPadding = 4.dp,
                textStyle = actionStyle,
            )
            CapsuleButton(
                text = stringResource(R.string.phone_clear_log),
                onClick = onClearLogs,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                filled = false,
                contentColor = CoralError,
                borderColor = CoralError.copy(alpha = 0.5f),
                horizontalPadding = 4.dp,
                textStyle = actionStyle,
            )
            CapsuleButton(
                text = stringResource(R.string.phone_feedback),
                enabled = !feedbackBusy,
                onClick = {
                    if (feedbackBusy) return@CapsuleButton
                    feedbackBusy = true
                    scope.launch {
                        try {
                            val prepared = withContext(Dispatchers.IO) {
                                HyperCarRepo.exportLogs()
                                GitHubFeedback.prepare(context, HyperCarRepo.snapshots.value.recentLogs)
                            }
                            clipboard.setText(AnnotatedString(prepared.clipboard))
                            val opened = GitHubFeedback.open(context, prepared.url)
                            onFeedback(
                                if (opened) {
                                    context.getString(R.string.phone_feedback_opened)
                                } else {
                                    context.getString(R.string.phone_feedback_no_browser, GitHubFeedback.REPO)
                                },
                            )
                        } finally {
                            feedbackBusy = false
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                filled = true,
                containerColor = ElectricCyan,
                borderColor = ElectricCyan,
                horizontalPadding = 4.dp,
                textStyle = actionStyle,
            )
        }

        // 内嵌导出路径条（仅在已导出时展开）
        AnimatedVisibility(visible = !lastExportPath.isNullOrBlank()) {
            Column {
                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.45f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCopyPath)
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.phone_exported_to),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                    Text(
                        text = lastExportPath.orEmpty(),
                        style = MonoLogLine,
                        color = MintGreen,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/* ---------- 搜索与级别筛选条 ---------- */

@Composable
private fun SearchAndFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: LogFilter,
    onFilterChange: (LogFilter) -> Unit,
    errorCount: Int,
    warnCount: Int,
) {
    val dark = LocalAppPalette.current.dark
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 轻量化玻璃搜索条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .liquidSurface(
                    radius = 14.dp,
                    tint = SurfaceInset.copy(alpha = if (dark) 0.72f else 0.86f),
                    rim = if (query.isNotEmpty()) ElectricCyan.copy(alpha = 0.55f) else StrokeGlass,
                )
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = if (query.isNotEmpty()) ElectricCyan else TextSecondary,
                modifier = Modifier.size(18.dp),
            )
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.phone_log_search_placeholder),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
                    cursorBrush = SolidColor(ElectricCyan),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.profile_clear_search),
                    tint = TextSecondary,
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                )
            }
        }

        // 级别筛选芯片（支持横滑，防止窄屏/大字/英文高计数时溢出）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChipPill(
                label = stringResource(R.string.phone_log_filter_all),
                selected = filter == LogFilter.ALL,
                accent = ElectricCyan,
                onClick = { onFilterChange(LogFilter.ALL) },
            )
            FilterChipPill(
                label = if (errorCount > 0) "${stringResource(R.string.phone_log_filter_error)} ($errorCount)"
                else stringResource(R.string.phone_log_filter_error),
                selected = filter == LogFilter.ERROR,
                accent = CoralError,
                onClick = { onFilterChange(LogFilter.ERROR) },
            )
            FilterChipPill(
                label = if (warnCount > 0) "${stringResource(R.string.phone_log_filter_warn)} ($warnCount)"
                else stringResource(R.string.phone_log_filter_warn),
                selected = filter == LogFilter.WARN,
                accent = AmberWarning,
                onClick = { onFilterChange(LogFilter.WARN) },
            )
        }
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val dark = LocalAppPalette.current.dark
    val tint = if (selected) accent.copy(alpha = if (dark) 0.18f else 0.12f)
    else SurfaceInset.copy(alpha = if (dark) 0.48f else 0.72f)
    val rim = if (selected) accent.copy(alpha = 0.65f) else StrokeGlass.copy(alpha = 0.8f)
    Box(
        modifier = Modifier
            .liquidSurface(radius = 100.dp, tint = tint, rim = rim, refract = false)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected) accent else TextSecondary,
            maxLines = 1,
        )
    }
}

/* ---------- 日志终端卡片 ---------- */

@Composable
private fun LogConsoleCard(
    entries: List<IndexedLogEntry>,
    hasAnyLogs: Boolean,
    lastLogId: Long,
    toast: String?,
    onCopyLine: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var followLatest by remember { mutableStateOf(true) }
    val showScrollTop by remember {
        derivedStateOf { !followLatest || listState.firstVisibleItemIndex > 2 }
    }
    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(
                listState.isScrollInProgress,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
            )
        }.collect { (scrolling, index, offset) ->
            if (scrolling) {
                followLatest = index == 0 && offset == 0
            } else if (index == 0 && offset == 0) {
                followLatest = true
            }
        }
    }

    GlassPanel(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (entries.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(if (hasAnyLogs) R.string.phone_log_no_matches else R.string.phone_no_logs_yet),
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary,
                    )
                    if (!hasAnyLogs) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.phone_empty_log_hint),
                            style = MonoLogLine,
                            color = TextSecondary,
                        )
                    }
                }
            } else {
                // 跟踪最新日志：因新日志插在 index=0，LazyColumn 按 key 锚定会把首项顶到 index>=1，
                // 所以用 followLatest 标记用户是否在顶部，而不是检查布局后的 firstVisibleItemIndex==0。
                LaunchedEffect(entries.firstOrNull()?.id, followLatest) {
                    if (followLatest && !listState.isScrollInProgress && entries.isNotEmpty()) {
                        listState.scrollToItem(0)
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    items(entries.size, key = { index -> entries[index].id }) { index ->
                        val entry = entries[index]
                        DiagnosticsLogRow(
                            entry = entry,
                            onCopyLine = { onCopyLine(entry.raw) },
                        )
                    }
                }
            }

            // 悬浮轻提示（不挤压列表布局）
            androidx.compose.animation.AnimatedVisibility(
                visible = toast != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp),
            ) {
                val dark = LocalAppPalette.current.dark
                Box(
                    modifier = Modifier
                        .liquidSurface(
                            radius = 100.dp,
                            tint = if (dark) Color(0xE60B1522) else Color(0xF0FFFFFF),
                            rim = MintGreen.copy(alpha = 0.65f),
                            refract = false,
                        )
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = toast.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MintGreen,
                        maxLines = 1,
                    )
                }
            }

            // 右下角悬浮「回顶部」按钮
            androidx.compose.animation.AnimatedVisibility(
                visible = showScrollTop,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
            ) {
                val dark = LocalAppPalette.current.dark
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .liquidSurface(
                            radius = 19.dp,
                            tint = if (dark) Color(0xE00C1626) else Color(0xEEFFFFFF),
                            rim = ElectricCyan.copy(alpha = 0.6f),
                            refract = false,
                        )
                        .clickable {
                            followLatest = true
                            scope.launch {
                                listState.scrollToItem(0)
                                followLatest = true
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.phone_log_scroll_top),
                        tint = ElectricCyan,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}

/** 诊断页日志行：左侧语义色条 + 时间戳 + 高亮模块前缀 + 正文；点击展开全文，长按复制该行。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DiagnosticsLogRow(
    entry: IndexedLogEntry,
    onCopyLine: () -> Unit,
) {
    var expanded by remember(entry.id) { mutableStateOf(false) }
    val dark = LocalAppPalette.current.dark
    val level = entry.parsed.level
    val levelColor = logLevelColor(level)
    val accentBarColor = when (level) {
        'E', 'W', 'I' -> levelColor.copy(alpha = 0.85f)
        else -> Color.Transparent
    }
    val rowBg = when {
        level == 'E' -> CoralError.copy(alpha = if (dark) 0.10f else 0.07f)
        level == 'W' -> AmberWarning.copy(alpha = if (dark) 0.08f else 0.06f)
        expanded -> ElectricCyan.copy(alpha = if (dark) 0.08f else 0.06f)
        else -> Color.Transparent
    }
    val moduleHighlight = ElectricCyan.copy(alpha = if (dark) 0.88f else 0.92f)
    val bodyColor = if (level == 'E') levelColor else TextPrimary.copy(alpha = if (dark) 0.84f else 0.86f)
    val styledBody = remember(entry.parsed.text, level, dark) {
        val text = entry.parsed.text
        val match = ModuleTagRegex.find(text)
        if (match == null || level == 'E') {
            AnnotatedString(text)
        } else {
            buildAnnotatedString {
                withStyle(SpanStyle(color = moduleHighlight, fontWeight = FontWeight.SemiBold)) {
                    append(text.substring(0, match.range.last + 1))
                }
                append(text.substring(match.range.last + 1))
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(8.dp))
            .background(rowBg)
            .combinedClickable(
                onClick = { expanded = !expanded },
                onLongClick = onCopyLine,
            )
            .padding(horizontal = 4.dp, vertical = 3.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(accentBarColor),
        )
        Spacer(modifier = Modifier.width(6.dp))
        if (entry.timestamp != null) {
            Text(
                text = entry.timestamp,
                style = MonoLogLine.copy(fontSize = 9.sp, lineHeight = 14.sp),
                color = TextSecondary.copy(alpha = 0.78f),
                maxLines = 1,
                softWrap = false,
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = styledBody,
            style = MonoLogLine.copy(lineHeight = 14.sp),
            color = bodyColor,
            maxLines = if (expanded) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** `12:34:56.789  ` 行前缀。 */
private val TimestampPrefixRegex = Regex("""^(\d{2}:\d{2}:\d{2}\.\d{3})\s+""")

/** 模块前缀，如 `AIRPLAY:`、`WIFI-IAP#1:`、`CORE:`。 */
private val ModuleTagRegex = Regex("""^[A-Z][A-Z0-9#_-]{1,22}:""")

/* ---------- 日志解析（供首页预览与诊断页共用） ---------- */

/** 解析出的日志：[level] 为 'E'/'W'/'I'/'D'，未知为 null；[text] 为去掉级别前缀的正文。 */
internal data class ParsedLogLine(val level: Char?, val text: String)

/**
 * 宽松解析日志级别：
 * - 行首 `E/xx: msg`、`E msg`、`[E] msg`
 * - 或行内出现 `E/`、`W/` 这类 logger 风格前缀（Rust log / android log 两种都兼容）
 */
internal fun parseLogLine(line: String): ParsedLogLine {
    val trimmed = line.trimStart()
    if (trimmed.isEmpty()) return ParsedLogLine(null, line)
    DiagnosticLogSeverity.leadingLevel(trimmed)?.let { level ->
        val prefix = when {
            trimmed.first() == '[' -> 3
            trimmed.length == 1 || trimmed[1].isWhitespace() -> 1
            else -> 2
        }
        return ParsedLogLine(level, trimmed.drop(prefix).trimStart())
    }
    val match = LogLevelRegex.find(trimmed)
    if (match != null) {
        return ParsedLogLine(match.groupValues[1][0], trimmed.substring(match.range.last + 1).trimStart())
    }
    // 大多数会话日志只有模块名和正文，显式日志级别优先。
    val error = DiagnosticLogSeverity.isCritical(trimmed) || DiagnosticLogSeverity.isFailure(trimmed)
    return ParsedLogLine(if (error) 'E' else null, trimmed)
}

// Require a token boundary: SPIKE:, CORE: and URLs must not be mistaken for E:/D:.
private val LogLevelRegex = Regex("""(?:^|\s|\[)([EWID])(?:/(?!/)|:(?![/\\])|\])\s?""")

/** 级别 → 颜色：E 红 / W 琥珀 / I 青 / D 与未知用次级灰。 */
@Composable
internal fun logLevelColor(level: Char?): Color = when (level) {
    'E' -> if (LocalAppPalette.current.dark) Color(0xFFFF7980) else Color(0xFFB51F30)
    'W' -> AmberWarning
    'I' -> ElectricCyan.copy(alpha = if (LocalAppPalette.current.dark) 0.8f else 1f)
    'D' -> MintGreen.copy(alpha = if (LocalAppPalette.current.dark) 0.55f else 1f)
    else -> TextSecondary
}

/** 级别标签（等宽占位，避免不同级别宽度跳动）。 */
internal fun levelTag(level: Char?): String = when (level) {
    'E' -> "E "
    'W' -> "W "
    'I' -> "I "
    'D' -> "D "
    else -> "  "
}
