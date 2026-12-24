package io.github.hypercar.ui.components

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.MonoDuration
import io.github.hypercar.ui.theme.NebulaViolet
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * 首页英雄大卡：全链路状态的唯一主视觉。
 *
 * - Idle：脉冲圆环 +「等待上车」
 * - Negotiating(step)：旋转弧线 + 步骤文案 + 每 300ms 呼吸点
 * - Connected(carName, sinceMillis)：大青绿勾 + 车名 + mm:ss 每秒刷新
 * - Failed(reason)：红色调 + 原因 + 重试
 * - 底部大按钮：未连接实心青胶囊「启动连接」/ 连接中描边「停止」/ 已连接暗红描边「断开」
 */
@Composable
fun StatusHeroCard(
    link: LinkState,
    connectionAttemptId: Long = 0L,
    autoConnectEnabled: Boolean = true,
    startEnabled: Boolean = true,
    startBlockReason: String? = null,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    onMakeDiscoverable: (() -> Unit)? = null,
    /** Same automatic-connection preference and prerequisites as the settings page. */
    onToggleAutoConnect: ((Boolean) -> Unit)? = null,
    autoConnectToggleEnabled: Boolean = true,
    /** 当前车机档案名（显示在标题上方，小字）。 */
    profileLabel: String? = null,
    badgeKey: String = "",
    modifier: Modifier = Modifier,
    idleHint: String? = null,
    connectedLabel: String = stringResource(R.string.phone_control_channel_connected),
    manualRetryHint: String = stringResource(R.string.phone_connection_retry_hint),
) {
    val accent = when (link) {
        is LinkState.Connected -> MintGreen
        is LinkState.Failed -> CoralError
        is LinkState.Negotiating -> if (link.mfiRejected) CoralError else ElectricCyan
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> ElectricCyan
    }
    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        glow = link !is LinkState.Idle,
        glowColor = accent,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            // Measure the switch first. Both sides of a crossfade share the remaining space.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    val width = maxWidth
                    val fontScale = LocalDensity.current.fontScale
                    val layout = remember(width, fontScale) { HeroHeaderLayout(width, fontScale) }
                    Crossfade(targetState = link, animationSpec = tween(300), label = "hero-state") { state ->
                        HeroHeadline(state, badgeKey, profileLabel, autoConnectEnabled,
                            idleHint, connectedLabel, manualRetryHint, layout)
                    }
                }
                if (onToggleAutoConnect != null) {
                    AutoConnectShortcut(autoConnectEnabled, autoConnectToggleEnabled, onToggleAutoConnect)
                }
            }
            // A touch-down on Start must never become Stop when automatic connection wins.
            key(connectionAttemptId, link.javaClass) {
                HeroAction(link = link, onStartClick = onStartClick, onStopClick = onStopClick, startEnabled = startEnabled)
            }
            if (onMakeDiscoverable != null && link is LinkState.Negotiating) {
                Text(stringResource(R.string.phone_bmw_invitation_hint),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                key(connectionAttemptId) {
                    CapsuleButton(stringResource(R.string.phone_enable_discoverability), onClick = onMakeDiscoverable, filled = false)
                }
            }
            if (!startEnabled && link !is LinkState.Connected && link !is LinkState.Negotiating) {
                Text(startBlockReason ?: stringResource(R.string.phone_complete_the_setup_guide_first), color = AmberWarning,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun AutoConnectShortcut(autoConnectEnabled: Boolean, autoConnectToggleEnabled: Boolean,
                                onToggleAutoConnect: (Boolean) -> Unit) {
    val toggleState = if (autoConnectEnabled) stringResource(R.string.phone_on) else stringResource(R.string.phone_off)
    IconToggleButton(
        checked = autoConnectEnabled,
        onCheckedChange = onToggleAutoConnect,
        enabled = autoConnectToggleEnabled,
        colors = IconButtonDefaults.iconToggleButtonColors(
            containerColor = Color.Transparent,
            contentColor = TextSecondary,
            checkedContainerColor = Color.Transparent,
            checkedContentColor = ElectricCyan,
        ),
        modifier = Modifier
            .size(48.dp)
            .liquidSurface(
                24.dp,
                if (autoConnectEnabled) ElectricCyan.copy(alpha = 0.14f) else StrokeGlass.copy(alpha = 0.35f),
                if (autoConnectEnabled) ElectricCyan.copy(alpha = 0.56f) else StrokeGlass,
            )
            .semantics { stateDescription = toggleState },
    ) {
        Icon(Icons.Rounded.Autorenew,
            contentDescription = stringResource(R.string.phone_auto_connect, if (autoConnectEnabled) stringResource(R.string.phone_on_tap_to_turn_off) else stringResource(R.string.phone_off_tap_to_turn_on)),
            modifier = Modifier.size(24.dp))
    }
}

/* ---------- 头部：图形 + 文案 ---------- */

/** Width inside the card, after reserving the optional 48 dp toggle and its gap. */
internal class HeroHeaderLayout(width: Dp, fontScale: Float) {
    // Give larger system text more space by shrinking the artwork first.
    private val room = ((width.value / fontScale.coerceAtLeast(1f) - 188f) / 76f).coerceIn(0f, 1f)
    val diameter = (44f + 44f * room).dp
    val gap = (8f + 10f * room).dp
    val textWidth = (width - diameter - gap).coerceAtLeast(0.dp)
    val timerSize = (14f + 4f * room).sp
    val statusGap = (4f + 4f * room).dp

    // Scaling sp is nonlinear on recent Android versions. Check the rendered widths
    // and allow for independent pixel rounding of the icon, gaps and text.
    fun fitScale(minimum: Float, measure: (Float) -> Dp): Float {
        val limit = textWidth - 2.dp
        if (measure(1f) <= limit) return 1f
        if (measure(minimum) >= limit) return minimum
        var low = minimum
        var high = 1f
        repeat(4) {
            val mid = (low + high) / 2
            if (measure(mid) <= limit) low = mid else high = mid
        }
        return low
    }
}

private fun TextStyle.scaledForHeader(scale: Float) = if (scale == 1f) this else copy(
    fontSize = fontSize * scale,
    lineHeight = lineHeight * scale,
    letterSpacing = letterSpacing * scale,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectedHeadline(name: String, label: String, sinceMillis: Long, layout: HeroHeaderLayout) {
    var nowMillis by remember(sinceMillis) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(sinceMillis) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val duration = formatDuration(nowMillis - sinceMillis)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val title = MaterialTheme.typography.titleLarge
    val body = MaterialTheme.typography.bodyMedium
    val timer = MonoDuration.copy(fontSize = layout.timerSize)
    fun width(text: String, style: TextStyle) = with(density) {
        measurer.measure(text, style = style, softWrap = false, maxLines = 1).size.width.toDp()
    }
    val titleScale = remember(name, layout, title, measurer) {
        layout.fitScale(16f / title.fontSize.value) { width(name, title.scaledForHeader(it)) }
    }
    // Monospace digits have equal advances. Refit at 100:00, not on each tick.
    val statusScale = remember(label, duration.length, layout, body, timer, measurer) {
        val minimum = with(density) { (12.dp.toSp().value / body.fontSize.value).coerceAtMost(1f) }
        layout.fitScale(minimum) {
            width(label, body.scaledForHeader(it)) + layout.statusGap + width(duration, timer.scaledForHeader(it))
        }
    }
    Text(name, style = title.scaledForHeader(titleScale), color = TextPrimary,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
    // If a localized label still cannot fit, keep both pieces inside the text
    // column. Never squeeze the label to one character per line beside the timer.
    FlowRow(horizontalArrangement = Arrangement.spacedBy(layout.statusGap)) {
        Text(label, style = body.scaledForHeader(statusScale), color = MintGreen.copy(alpha = 0.9f),
            modifier = Modifier.align(Alignment.CenterVertically))
        Text(duration, style = timer.scaledForHeader(statusScale), color = TextPrimary,
            maxLines = 1, softWrap = false, modifier = Modifier.align(Alignment.CenterVertically))
    }
}

@Composable
private fun HeroHeadline(
    link: LinkState,
    badgeKey: String,
    profileLabel: String?,
    autoConnectEnabled: Boolean,
    idleHint: String?,
    connectedLabel: String,
    manualRetryHint: String,
    layout: HeroHeaderLayout,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
        HeroGlyph(link, badgeKey, profileLabel.orEmpty(), layout.diameter)
        HeroHeadlineText(link, profileLabel, autoConnectEnabled,
            idleHint, connectedLabel, manualRetryHint, layout, Modifier.weight(1f))
    }
}

@Composable
private fun HeroHeadlineText(
    link: LinkState,
    profileLabel: String?,
    autoConnectEnabled: Boolean,
    idleHint: String?,
    connectedLabel: String,
    manualRetryHint: String,
    layout: HeroHeaderLayout,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val manuallyPaused = autoConnectEnabled && remember(io.github.hypercar.settings.SettingsRevision.value) {
        io.github.hypercar.settings.SettingsStore.standbyPaused
    }
    var pauseTick by remember { mutableLongStateOf(0L) }
    val pauseRemaining = remember(link, autoConnectEnabled, manuallyPaused, pauseTick) {
        io.github.hypercar.session.HyperCarRepo.automaticPauseRemaining
    }
    LaunchedEffect(link is LinkState.Idle, autoConnectEnabled, manuallyPaused, pauseRemaining > 0) {
        if (link is LinkState.Idle && autoConnectEnabled && !manuallyPaused && pauseRemaining > 0) {
            while (io.github.hypercar.session.HyperCarRepo.automaticPauseRemaining > 0) {
                delay(30_000L)
                pauseTick++
            }
            pauseTick++
        }
    }
    val paused = manuallyPaused || (autoConnectEnabled && pauseRemaining > 0)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (link) {
            is LinkState.Idle -> {
                Text(
                    text = if (paused) stringResource(R.string.phone_auto_connect_paused) else if (autoConnectEnabled) stringResource(R.string.phone_waiting_for_your_car) else stringResource(R.string.phone_manual_connection),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = idleHint ?: if (manuallyPaused) stringResource(R.string.notification_standby_paused)
                        else if (paused) stringResource(R.string.phone_auto_connect_pause_remaining, (pauseRemaining + 59_999) / 60_000)
                        else if (autoConnectEnabled) stringResource(R.string.phone_automatic_listening_hint) else stringResource(R.string.phone_manual_connection_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )

            }

            is LinkState.Negotiating -> if (link.mfiRejected) {
                Text(stringResource(R.string.phone_mfi_failed), style = MaterialTheme.typography.titleLarge, color = CoralError)
                Text(stringResource(R.string.phone_mfi_retry_hint), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            } else {
                Text(
                    text = stringResource(R.string.phone_negotiating_connection),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = link.step.localizedStatus(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ElectricCyan,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    BreathingDots()
                }
            }

            is LinkState.Connected -> ConnectedHeadline(
                link.carName, connectedLabel, link.sinceMillis, layout,
            )

            is LinkState.Failed -> {
                Text(
                    text = stringResource(R.string.phone_connection_failed),
                    style = MaterialTheme.typography.titleLarge,
                    color = CoralError,
                )
                Text(
                    text = remember(context, LocalConfiguration.current, link) {
                        link.profileBlock?.display(context) ?: link.reason.localizedStatus(context)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (link.recoverable) stringResource(R.string.phone_recoverable_connection_hint) else manualRetryHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = AmberWarning.copy(alpha = 0.9f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            is LinkState.Stopping -> {
                Text(
                    text = stringResource(R.string.phone_disconnecting),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_releasing_the_session),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }
        }
        if (!profileLabel.isNullOrBlank()) {
            Text(profileLabel, style = MaterialTheme.typography.labelMedium,
                color = TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/* ---------- 图形（每状态一个） ---------- */

@Composable
private fun HeroGlyph(link: LinkState, badgeKey: String, profileLabel: String, diameter: Dp) {
    Box(
        modifier = Modifier.size(diameter),
        contentAlignment = Alignment.Center,
    ) {
        when (link) {
            is LinkState.Idle -> IdleGlyph(badgeKey, profileLabel, diameter)
            is LinkState.Negotiating -> if (link.mfiRejected) FailedGlyph() else ArcGlyph(
                colors = listOf(ElectricCyan, NebulaViolet, ElectricCyan),
                centerIcon = Icons.Rounded.Bluetooth,
                centerTint = ElectricCyan,
            )
            is LinkState.Stopping -> ArcGlyph(
                colors = listOf(TextSecondary, StrokeGlass, TextSecondary),
                centerIcon = Icons.Rounded.Close,
                centerTint = TextSecondary,
            )
            is LinkState.Connected -> ConnectedGlyph()
            is LinkState.Failed -> FailedGlyph()
        }
    }
}

@Composable
private fun IdleGlyph(badgeKey: String, profileLabel: String, diameter: Dp) {
    val accent = ElectricCyan

    val transition = rememberInfiniteTransition(label = "idle-pulse")
    val pulse by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse-scale",
    )
    val pulseAlpha by transition.animateFloat(
        initialValue = 0.34f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse-alpha",
    )
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            color = accent.copy(alpha = pulseAlpha),
            radius = size.minDimension / 2f * pulse,
        )
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            color = accent.copy(alpha = 0.22f),
            radius = size.minDimension / 2f - 1.dp.toPx(),
            style = Stroke(width = 1.5.dp.toPx()),
        )
    }
    CarBrandBadge(badgeKey, profileLabel, size = diameter * (58f / 88f), framed = false)
}

@Composable
private fun ArcGlyph(
    colors: List<Color>,
    centerIcon: ImageVector,
    centerTint: Color,
) {
    val transition = rememberInfiniteTransition(label = "arc-spin")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "arc-rotation",
    )
    val breath by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(300), RepeatMode.Reverse),
        label = "arc-breath",
    )
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .rotate(rotation),
    ) {
        val stroke = 3.5.dp.toPx()
        val pad = stroke
        drawArc(
            brush = Brush.sweepGradient(colors),
            startAngle = -90f,
            sweepAngle = 300f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(size.width - 2 * pad, size.height - 2 * pad),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
            alpha = breath,
        )
    }
    Icon(
        imageVector = centerIcon,
        contentDescription = null,
        tint = centerTint,
        modifier = Modifier.fillMaxSize(30f / 88f),
    )
}

@Composable
private fun ConnectedGlyph() {
    val success = MintGreen
    val accent = ElectricCyan

    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            brush = Brush.linearGradient(
                listOf(success.copy(alpha = 0.24f), accent.copy(alpha = 0.10f)),
            ),
        )
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            color = success.copy(alpha = 0.55f),
            radius = size.minDimension / 2f - 1.dp.toPx(),
            style = Stroke(width = 1.5.dp.toPx()),
        )
    }
    Icon(
        imageVector = Icons.Rounded.Check,
        contentDescription = stringResource(R.string.phone_connected),
        tint = success,
        modifier = Modifier.fillMaxSize(0.5f),
    )
}

@Composable
private fun FailedGlyph() {
    val error = CoralError
    val warning = AmberWarning

    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            brush = Brush.linearGradient(
                listOf(error.copy(alpha = 0.22f), warning.copy(alpha = 0.10f)),
            ),
        )
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawCircle(
            color = error.copy(alpha = 0.55f),
            radius = size.minDimension / 2f - 1.dp.toPx(),
            style = Stroke(width = 1.5.dp.toPx()),
        )
    }
    Icon(
        imageVector = Icons.Rounded.Warning,
        contentDescription = stringResource(R.string.phone_failed),
        tint = error,
        modifier = Modifier.fillMaxSize(40f / 88f),
    )
}

/** 协商步骤尾部的三点呼吸（300ms 周期）。 */
@Composable
private fun BreathingDots(modifier: Modifier = Modifier) {
    val accent = ElectricCyan

    val transition = rememberInfiniteTransition(label = "step-dots")
    val alpha by transition.animateFloat(
        initialValue = 0.2f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(300), RepeatMode.Reverse),
        label = "dot-alpha",
    )
    Row(
        modifier = modifier.padding(start = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        repeat(3) {
            Canvas(modifier = Modifier.size(4.dp)) {
                drawCircle(color = accent.copy(alpha = alpha))
            }
        }
    }
}

/* ---------- 底部主按钮 ---------- */

@Composable
private fun HeroAction(
    link: LinkState,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    startEnabled: Boolean,
) {
    val buttonModifier = Modifier
        .fillMaxWidth()
        .height(52.dp)
    when (link) {
        is LinkState.Connected -> CapsuleButton(
            text = stringResource(R.string.phone_disconnect),
            onClick = onStopClick,
            modifier = buttonModifier,
            filled = false,
            contentColor = CoralError,
            borderColor = CoralError.copy(alpha = 0.65f),
            leadingIcon = Icons.Rounded.Close,
        )

        is LinkState.Negotiating -> CapsuleButton(
            text = stringResource(R.string.phone_stop),
            onClick = onStopClick,
            modifier = buttonModifier,
            filled = false,
            contentColor = ElectricCyan,
            borderColor = ElectricCyan.copy(alpha = 0.6f),
            leadingIcon = Icons.Rounded.Close,
        )

        is LinkState.Stopping -> CapsuleButton(
            text = stringResource(R.string.phone_stopping),
            onClick = { },
            modifier = buttonModifier,
            enabled = false,
            filled = false,
            contentColor = TextSecondary,
            borderColor = StrokeGlass,
        )

        is LinkState.Failed -> CapsuleButton(
            text = stringResource(R.string.phone_retry_connection),
            onClick = onStartClick,
            enabled = startEnabled,
            modifier = buttonModifier,
            filled = true,
            leadingIcon = Icons.Rounded.Refresh,
        )

        is LinkState.Idle -> CapsuleButton(
            text = stringResource(R.string.phone_start_connection),
            onClick = onStartClick,
            enabled = startEnabled,
            modifier = buttonModifier,
            filled = true,
            leadingIcon = Icons.Rounded.PowerSettingsNew,
        )
    }
}

/** mm:ss（分钟上限自然进位，超过 99 分钟显示 3 位分钟）。 */
internal fun formatDuration(millis: Long): String {
    val totalSeconds = millis.coerceAtLeast(0L) / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}




