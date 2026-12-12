package io.github.hypercar.carui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.hypercar.R

/** Real partial/final results only; no placeholder transcription or command execution. */
@Composable
fun CarSpeechPanel(modifier: Modifier = Modifier) {
    val state by CarSpeechValidation.state.collectAsState()
    val message = state.message ?: return
    Surface(modifier = modifier.carGlass(16.dp, CarGlass.Popup),
        color = Color.Transparent, contentColor = CarInk) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Text(carString(R.string.car_speech_verification), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { CarSpeechValidation.cancel() }) { Text(if (state.active) carString(R.string.car_cancel) else carString(R.string.car_close)) }
            }
            val context = androidx.compose.ui.platform.LocalContext.current
            if (state.final && !state.active) TextButton(onClick = { CarSpeechValidation.sendFinalText(context) }) {
                Text(carString(R.string.car_send_to_xiaoai))
            }
            Text(message.localized(), style = MaterialTheme.typography.bodyMedium)
            if (state.text.isNotEmpty()) Text(state.text, style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(top = 8.dp))
            if (state.bytesWritten > 0) Text(carString(R.string.car_audio_submitted, state.bytesWritten / 32),
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        }
    }
}
