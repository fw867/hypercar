package io.github.hypercar.carui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.voice.VoiceAssistantController
import io.github.hypercar.voice.VoiceMicSource
import io.github.hypercar.voice.VoiceStage

/** Top glass voice assistant overlay for the self-rendered CarUI (home screen). */
@Composable
fun CarSpeechPanel(modifier: Modifier = Modifier) {
    val state by VoiceAssistantController.state.collectAsStateWithLifecycle()
    if (!state.visible) return

    val stageIcon = when (state.stage) {
        VoiceStage.LISTENING -> Icons.Rounded.Mic
        VoiceStage.RECOGNIZING -> Icons.Rounded.GraphicEq
        VoiceStage.THINKING -> Icons.Rounded.AutoAwesome
        VoiceStage.SPEAKING -> Icons.AutoMirrored.Rounded.VolumeUp
        VoiceStage.ERROR -> Icons.Rounded.ErrorOutline
        VoiceStage.IDLE -> Icons.Rounded.Mic
    }
    val stageColor = when (state.stage) {
        VoiceStage.LISTENING -> Color(0xFF1E90FF)
        VoiceStage.RECOGNIZING -> Color(0xFF7B51EB)
        VoiceStage.THINKING -> Color(0xFF00BFA5)
        VoiceStage.SPEAKING -> Color(0xFF22C55E)
        VoiceStage.ERROR -> Color(0xFFEF4444)
        VoiceStage.IDLE -> CarAccent
    }
    val stageLabel = when (state.stage) {
        VoiceStage.LISTENING -> carString(R.string.car_voice_listening)
        VoiceStage.RECOGNIZING -> carString(R.string.car_voice_recognizing)
        VoiceStage.THINKING -> carString(R.string.car_voice_thinking)
        VoiceStage.SPEAKING -> carString(R.string.car_voice_speaking)
        VoiceStage.ERROR -> carString(R.string.car_voice_error)
        VoiceStage.IDLE -> ""
    }
    val micBadge = if (state.micSource == VoiceMicSource.CAR) {
        carString(R.string.car_voice_mic_car)
    } else {
        carString(R.string.car_voice_mic_phone)
    }

    Surface(
        modifier = modifier.carGlass(20.dp, CarGlass.Popup),
        color = Color.Transparent,
        contentColor = CarInk,
    ) {
        Column(Modifier.padding(horizontal = 22.dp, vertical = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(stageColor.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(stageIcon, contentDescription = null, tint = stageColor, modifier = Modifier.size(22.dp))
                }
                Text(
                    text = stageLabel,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(CarInk.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = micBadge,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = CarInk.copy(alpha = 0.88f),
                    )
                }
                IconButton(
                    onClick = { VoiceAssistantController.cancel(resumeMusic = true) },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = carString(R.string.car_close), tint = CarInk)
                }
            }

            if (state.stage == VoiceStage.LISTENING) {
                val smoothLevel by animateFloatAsState(
                    targetValue = state.level.coerceIn(0.06f, 1f),
                    animationSpec = tween(durationMillis = 90),
                    label = "car-voice-level",
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(CarInk.copy(alpha = 0.14f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(smoothLevel)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(stageColor),
                    )
                }
                if (state.transcript.isBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = carString(R.string.car_voice_listen_hint),
                        fontSize = 18.sp,
                        color = CarInk.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Live / final user transcript
            if (state.transcript.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = carString(R.string.car_voice_input_label),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = stageColor,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        text = state.transcript,
                        fontSize = 24.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Assistant spoken output
            if (state.reply.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(CarInk.copy(alpha = 0.09f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = carString(R.string.car_voice_output_label),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF22C55E),
                        modifier = Modifier.padding(top = 3.dp),
                    )
                    Text(
                        text = state.reply,
                        fontSize = 20.sp,
                        lineHeight = 26.sp,
                        color = CarInk.copy(alpha = 0.94f),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (state.error.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = state.error,
                    fontSize = 18.sp,
                    color = Color(0xFFFF8A80),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
