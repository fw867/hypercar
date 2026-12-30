package io.github.hypercar.ui.components

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.HudGuidanceStatus
import io.github.hypercar.core.PipelineStatus
import io.github.hypercar.core.VideoOutputMode
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/** Sender-side observations. Green confirms only the labelled stage or counter. */
@Composable
fun ConnectionStageCard(pipeline: PipelineDiagnostics, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val p = pipeline
    val neutral = TextSecondary
    val success = MintGreen
    val error = CoralError
    fun color(status: PipelineStatus) = when (status) {
        PipelineStatus.SUCCESS -> success
        PipelineStatus.ERROR -> error
        PipelineStatus.NEUTRAL -> neutral
    }
    fun observed(yes: Boolean) = if (p.active && yes) success else neutral
    fun age(ms: Long?) = ms?.let { context.getString(R.string.phone_seconds_ago, it / 1000) } ?: context.getString(R.string.phone_no_data)
    fun bytes(value: Long?): String = when {
        value == null -> context.getString(R.string.phone_unknown)
        value >= 1024 * 1024 -> "${value / (1024 * 1024)}MB"
        value >= 1024 -> "${value / 1024}KB"
        else -> "${value}B"
    }
    @Composable
    fun Facts(vararg facts: Pair<String, Color>) {
        Text(buildAnnotatedString {
            facts.forEach { (value, tint) -> withStyle(SpanStyle(color = tint)) { append(value) } }
        }, fontSize = 11.sp, lineHeight = 15.sp)
    }

    GlassPanel(modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(6.dp).background(if (p.active) success else neutral, CircleShape))
                Text(stringResource(R.string.phone_connection_stages), color = TextPrimary, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                Text(if (p.active) stringResource(R.string.phone_live_session) else stringResource(R.string.phone_waiting_for_data), color = neutral,
                    fontSize = 10.sp, lineHeight = 13.sp)
            }
            if (p.generation <= 0) {
                Text(stringResource(R.string.phone_reading_the_current_connection_state), color = neutral, fontSize = 11.sp, lineHeight = 15.sp)
            } else {
                Text(p.activationLabel.localizedStatus(), color = if (p.activationFailure != null) error else neutral,
                    fontSize = 11.sp, lineHeight = 15.sp)
                if (p.active && p.checkBmwBluetoothAddress) {
                    Text(stringResource(R.string.phone_bmw_handoff_address), color = TextPrimary,
                        fontSize = 11.sp, lineHeight = 15.sp)
                }
                fun activationColor(accepted: Boolean, attempted: Boolean = true) = when {
                    accepted -> success
                    p.activationFailure != null && attempted -> error
                    else -> neutral
                }
                Facts(stringResource(R.string.phone_activation) to neutral, (if (p.recordAccepted) "RECORD ✓" else stringResource(R.string.phone_record_pending)) to activationColor(p.recordAccepted),
                    "   ·   " to neutral, (if (p.resourcesAccepted) stringResource(R.string.phone_resources_acknowledged) else stringResource(R.string.phone_resources_pending)) to activationColor(p.resourcesAccepted, p.recordAccepted),
                    "   ·   " to neutral, (if (p.videoChannelReady) stringResource(R.string.phone_video_tcp) else stringResource(R.string.phone_video_tcp_pending)) to activationColor(p.videoChannelReady, p.screenSetupAccepted))
                Facts(stringResource(R.string.phone_control) to neutral, (if (p.controlReady) stringResource(R.string.phone_ready) else stringResource(R.string.phone_negotiating)) to color(p.controlStatus),
                    "   ·   Wi-Fi iAP2 " to neutral, p.wifiLabel.localizedStatus() to color(p.wifiStatus))
                if (p.active) p.hudGuidance?.let { hud ->
                    val label = when (hud) {
                        HudGuidanceStatus.NOT_DECLARED -> R.string.phone_hud_not_declared
                        HudGuidanceStatus.AUTH_TIMEOUT -> R.string.phone_hud_auth_timeout
                        HudGuidanceStatus.AUTH_FAILED -> R.string.phone_hud_auth_failed
                        HudGuidanceStatus.WAIT_SUBSCRIPTION -> R.string.phone_hud_wait_subscription
                        HudGuidanceStatus.WAIT_SOURCE -> R.string.phone_hud_wait_source
                        HudGuidanceStatus.WAIT_TRIP -> R.string.phone_hud_wait_trip
                        HudGuidanceStatus.READY -> R.string.phone_hud_ready
                    }
                    val tint = when (hud) {
                        HudGuidanceStatus.AUTH_TIMEOUT, HudGuidanceStatus.AUTH_FAILED -> error
                        HudGuidanceStatus.READY -> success
                        else -> neutral
                    }
                    Facts("HUD  " to neutral, stringResource(label) to tint)
                }
                Facts(stringResource(R.string.phone_video_heading) to neutral, p.videoLabel.localizedStatus() to color(p.videoStatus),
                    stringResource(R.string.phone_audio_counter_heading) to neutral, p.audioChannelLabel.localizedStatus() to color(p.audioStatus),
                    stringResource(R.string.phone_screen_owner_heading) to neutral, when (p.screenOwned) { true -> stringResource(R.string.phone_phone); false -> stringResource(R.string.phone_head_unit); null -> context.getString(R.string.phone_unknown) } to neutral)
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                if (p.active) {
                    val mode = when (p.currentVideoOutputMode) {
                        VideoOutputMode.PASSTHROUGH -> stringResource(R.string.phone_video_passthrough)
                        VideoOutputMode.TRANSCODED -> stringResource(R.string.phone_video_transcoded)
                        VideoOutputMode.SELF_DRAWN -> stringResource(R.string.phone_video_self_drawn)
                        null -> null
                    }
                    val output = listOfNotNull(p.videoFormat, mode).joinToString(" · ").ifEmpty {
                        stringResource(R.string.phone_waiting_for_output)
                    }
                    Facts(stringResource(R.string.phone_head_unit_reports) to neutral, p.displayDeclarationLabel.localizedStatus() to neutral)
                    Facts(stringResource(R.string.phone_video_output_heading) to neutral, output to observed(p.videoFormat != null || mode != null))
                    if (p.videoProjectionFailed) {
                        Text(stringResource(R.string.phone_video_projection_failed), color = error, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                }
                Facts(stringResource(R.string.phone_video_heading) to neutral, stringResource(R.string.phone_frames_written, p.writtenFrames) to observed(p.writtenFrames > 0),
                    stringResource(R.string.phone_video_source_counts, p.sourceUnits, p.uiRequests, p.rebuilds) to neutral)
                Facts(stringResource(R.string.phone_audio_heading) to neutral, stringResource(R.string.phone_packets_written, p.audioPackets) to observed(p.audioPackets > 0),
                    " / " to neutral, stringResource(R.string.phone_non_silent_pcm_packets, p.signalPackets) to observed(p.signalPackets > 0))
                Facts(stringResource(R.string.phone_timing_heading) to neutral, stringResource(R.string.phone_requests_replies, p.timingRequests, p.timingReplies) to color(p.timingStatus),
                    stringResource(R.string.phone_last_reply, age(p.timingReplyAgeMs)) to neutral,
                    if (p.timingSendErrors + p.timingReceiveErrors > 0)
                        stringResource(R.string.phone_io_errors, p.timingSendErrors + p.timingReceiveErrors) to color(p.timingStatus)
                    else "" to neutral)
                Facts("TCP " to neutral, stringResource(R.string.phone_tcp_acknowledged, bytes(p.tcpAckedBytes)) to color(p.tcpStatus),
                    stringResource(R.string.phone_tcp_queue_retransmissions, bytes(p.tcpQueuedBytes), p.tcpRetransmissions ?: context.getString(R.string.phone_unknown)) to neutral)
                Facts(stringResource(R.string.phone_tcp_sample_age, age(p.tcpSampleAgeMs)) to neutral,
                    when {
                        p.tcpInfoError != null -> stringResource(R.string.phone_sampling_failed, p.tcpInfoError) to color(p.tcpStatus)
                        p.tcpStatus == PipelineStatus.ERROR -> stringResource(R.string.phone_tcp_closed) to color(p.tcpStatus)
                        else -> "" to neutral
                    })
            }
            Text(stringResource(R.string.phone_local_observations_hint), color = neutral,
                fontSize = 10.sp, lineHeight = 13.sp)
        }
    }
}
