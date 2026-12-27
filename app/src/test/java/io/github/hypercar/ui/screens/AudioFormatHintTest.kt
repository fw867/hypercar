package io.github.hypercar.ui.screens

import io.github.hypercar.R
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioFormatHintTest {
    @Test fun savedCodecValuesSelectTheCorrespondingHint() {
        assertEquals(R.string.phone_audio_format_auto_hint, audioFormatHint("auto"))
        assertEquals(R.string.phone_audio_format_pcm_hint, audioFormatHint("pcm"))
        assertEquals(R.string.phone_audio_format_aac_hint, audioFormatHint("aac"))
    }
}
