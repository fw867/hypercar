package io.github.hypercar.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.hypercar.R
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.voice.OpenAiChatClient
import kotlinx.coroutines.launch

private data class UnifiedCloudPreset(
    val id: String,
    val labelRes: Int,
    val descRes: Int,
    val baseUrl: String,
    val llmModel: String,
    val asrModel: String,
)

private val UnifiedCloudPresets = listOf(
    UnifiedCloudPreset(
        id = "deepseek",
        labelRes = R.string.phone_voice_preset_deepseek,
        descRes = R.string.phone_voice_preset_deepseek_desc,
        baseUrl = "https://api.deepseek.com/v1",
        llmModel = "deepseek-chat",
        asrModel = "deepseek-asr",
    ),
    UnifiedCloudPreset(
        id = "mimo",
        labelRes = R.string.phone_voice_preset_mimo,
        descRes = R.string.phone_voice_preset_mimo_desc,
        baseUrl = "https://api.xiaomimimo.com/v1",
        llmModel = "mimo-v2.6-flash",
        asrModel = "mimo-v2.6-flash",
    ),
    UnifiedCloudPreset(
        id = "siliconflow",
        labelRes = R.string.phone_voice_preset_siliconflow,
        descRes = R.string.phone_voice_preset_siliconflow_desc,
        baseUrl = "https://api.siliconflow.cn/v1",
        llmModel = "Qwen/Qwen2.5-7B-Instruct",
        asrModel = "FunAudioLLM/SenseVoiceSmall",
    ),
    UnifiedCloudPreset(
        id = "openai",
        labelRes = R.string.phone_voice_preset_openai,
        descRes = R.string.phone_voice_preset_openai_desc,
        baseUrl = "https://api.openai.com/v1",
        llmModel = "gpt-4o-mini",
        asrModel = "gpt-4o-mini-transcribe",
    ),
    UnifiedCloudPreset(
        id = "groq",
        labelRes = R.string.phone_voice_preset_groq,
        descRes = R.string.phone_voice_preset_groq_desc,
        baseUrl = "https://api.groq.com/openai/v1",
        llmModel = "llama-3.3-70b-versatile",
        asrModel = "whisper-large-v3-turbo",
    ),
    UnifiedCloudPreset(
        id = "custom",
        labelRes = R.string.phone_voice_preset_custom,
        descRes = R.string.phone_voice_preset_custom_desc,
        baseUrl = "",
        llmModel = "",
        asrModel = "",
    ),
)

private fun matchUnifiedPreset(baseUrl: String, asrModel: String): String {
    val u = baseUrl.trim().trimEnd('/')
    val a = asrModel.trim()
    if (u.isEmpty()) return UnifiedCloudPresets.first().id
    return UnifiedCloudPresets.firstOrNull {
        it.id != "custom" && it.baseUrl.trimEnd('/').equals(u, ignoreCase = true) &&
            (a.isEmpty() || it.asrModel == a)
    }?.id ?: "custom"
}

@Composable
internal fun VoiceAssistantSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision = SettingsRevision.value
    val lifecycleOwner = LocalLifecycleOwner.current
    var micCheckVersion by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) micCheckVersion++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { micCheckVersion++ }
    val micGranted = remember(micCheckVersion) {
        AppPermissions.isGranted(context, PermGroup.Microphone)
    }
    val amapInstalled = remember {
        io.github.hypercar.carui.MapApps.installed(context).contains(io.github.hypercar.carui.MapProvider.AMAP)
    }

    var mode by remember(revision, amapInstalled) {
        val raw = SettingsStore.selfVoiceAssistantMode
        mutableStateOf(if (raw == "amap" && !amapInstalled) "system" else raw)
    }

    var cloudUrl by remember(revision) {
        mutableStateOf(SettingsStore.voiceCloudAsrBaseUrl.ifBlank { SettingsStore.voiceLlmBaseUrl })
    }
    var cloudKey by remember(revision) {
        mutableStateOf(SettingsStore.voiceCloudAsrApiKey.ifBlank { SettingsStore.voiceLlmApiKey })
    }
    var llmModel by remember(revision) { mutableStateOf(SettingsStore.voiceLlmModel) }
    var asrModel by remember(revision) { mutableStateOf(SettingsStore.voiceCloudAsrModel) }
    var presetId by remember(revision) { mutableStateOf(matchUnifiedPreset(cloudUrl, asrModel)) }

    val activePreset = UnifiedCloudPresets.firstOrNull { it.id == presetId } ?: UnifiedCloudPresets.first()

    fun persistUnifiedCloud(url: String, key: String, llm: String, asr: String) {
        SettingsStore.voiceLlmBaseUrl = url
        SettingsStore.voiceLlmApiKey = key
        SettingsStore.voiceLlmModel = llm
        SettingsStore.voiceCloudAsrBaseUrl = url
        SettingsStore.voiceCloudAsrApiKey = key
        SettingsStore.voiceCloudAsrModel = asr
    }

    var testingLlm by remember { mutableStateOf(false) }
    var testLlmStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    // 1. Assistant mode
    SectionLabel(stringResource(R.string.phone_voice_mode_title))
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AdaptiveChoiceGroup(
                options = buildList {
                    add("system" to stringResource(R.string.phone_voice_mode_system))
                    if (amapInstalled) add("amap" to stringResource(R.string.phone_voice_mode_amap))
                    add("builtin" to stringResource(R.string.phone_voice_mode_builtin))
                },
                selected = mode,
                onSelect = {
                    mode = it
                    SettingsStore.selfVoiceAssistantMode = it
                    if (it != "amap" && !micGranted) {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                labelStyle = MaterialTheme.typography.labelMedium,
            )
            Text(
                stringResource(R.string.phone_voice_mode_hint),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
            if (mode != "amap" && !micGranted) {
                Text(
                    stringResource(R.string.phone_voice_mic_missing_hint),
                    color = AmberWarning,
                    style = MaterialTheme.typography.bodySmall,
                )
                CapsuleButton(
                    text = stringResource(R.string.phone_voice_grant_microphone),
                    onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )
            }
        }
    }

    if (mode != "builtin") return

    // 2. Unified Cloud Service (Cloud ASR + AI chat; System TTS plays over car audio)
    SectionLabel(stringResource(R.string.phone_voice_cloud_service_title))
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.phone_voice_cloud_service_hint),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )

            PresetDropdown(
                label = stringResource(R.string.phone_voice_provider_label),
                presets = UnifiedCloudPresets,
                selected = activePreset,
                onSelect = { preset ->
                    presetId = preset.id
                    testLlmStatus = null
                    if (preset.id != "custom") {
                        cloudUrl = preset.baseUrl
                        llmModel = preset.llmModel
                        asrModel = preset.asrModel
                        persistUnifiedCloud(cloudUrl, cloudKey, llmModel, asrModel)
                    }
                },
            )

            if (presetId != "custom") {
                Text(
                    text = stringResource(R.string.phone_voice_unified_preset_summary, activePreset.llmModel, activePreset.asrModel),
                    color = TextSecondary,
                    style = MaterialTheme.typography.labelSmall,
                )
            } else {
                VoiceTextField(
                    value = cloudUrl,
                    onValueChange = {
                        cloudUrl = it
                        persistUnifiedCloud(cloudUrl, cloudKey, llmModel, asrModel)
                    },
                    label = stringResource(R.string.phone_voice_base_url),
                    placeholder = "https://api.openai.com/v1",
                )
                VoiceTextField(
                    value = asrModel,
                    onValueChange = {
                        asrModel = it
                        persistUnifiedCloud(cloudUrl, cloudKey, llmModel, asrModel)
                    },
                    label = stringResource(R.string.phone_voice_asr_model_name),
                    placeholder = "FunAudioLLM/SenseVoiceSmall / whisper-1",
                )
                VoiceTextField(
                    value = llmModel,
                    onValueChange = {
                        llmModel = it
                        persistUnifiedCloud(cloudUrl, cloudKey, llmModel, asrModel)
                    },
                    label = stringResource(R.string.phone_voice_llm_model_name),
                    placeholder = "gpt-4o-mini / Qwen/Qwen2.5-7B-Instruct",
                )
            }

            VoiceTextField(
                value = cloudKey,
                onValueChange = {
                    cloudKey = it
                    val effectiveUrl = if (presetId != "custom") activePreset.baseUrl else cloudUrl
                    val effectiveLlm = if (presetId != "custom") activePreset.llmModel else llmModel
                    val effectiveAsr = if (presetId != "custom") activePreset.asrModel else asrModel
                    cloudUrl = effectiveUrl
                    llmModel = effectiveLlm
                    asrModel = effectiveAsr
                    persistUnifiedCloud(effectiveUrl, it, effectiveLlm, effectiveAsr)
                },
                label = stringResource(R.string.phone_voice_api_key),
                placeholder = "sk-...",
                secret = true,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val effectiveUrl = if (presetId != "custom") activePreset.baseUrl else cloudUrl
                val effectiveLlm = if (presetId != "custom") activePreset.llmModel else llmModel
                val effectiveAsr = if (presetId != "custom") activePreset.asrModel else asrModel
                CapsuleButton(
                    text = if (testingLlm) stringResource(R.string.phone_voice_testing)
                    else stringResource(R.string.phone_voice_test_connection),
                    enabled = !testingLlm && effectiveUrl.isNotBlank() && effectiveLlm.isNotBlank(),
                    modifier = Modifier.height(40.dp),
                    onClick = {
                        persistUnifiedCloud(effectiveUrl, cloudKey, effectiveLlm, effectiveAsr)
                        testingLlm = true
                        testLlmStatus = null
                        scope.launch {
                            val res = OpenAiChatClient.testConnection(effectiveUrl, cloudKey, effectiveLlm)
                            testingLlm = false
                            testLlmStatus = res.fold(
                                onSuccess = { true to it },
                                onFailure = { false to (it.message ?: it.javaClass.simpleName) },
                            )
                        }
                    },
                )
                testLlmStatus?.let { (ok, msg) ->
                    Text(
                        text = msg,
                        color = if (ok) MintGreen else CoralError,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetDropdown(
    label: String,
    presets: List<UnifiedCloudPreset>,
    selected: UnifiedCloudPreset,
    onSelect: (UnifiedCloudPreset) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, StrokeGlass, shape)
                .clickable { expanded = true }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = TextSecondary, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(selected.labelRes),
                    color = TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Icon(
                imageVector = Icons.Rounded.ArrowDropDown,
                contentDescription = null,
                tint = TextSecondary,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            presets.forEach { preset ->
                val isSelected = preset.id == selected.id
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(
                                text = stringResource(preset.labelRes),
                                color = if (isSelected) ElectricCyan else TextPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(preset.descRes),
                                color = TextSecondary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    },
                    trailingIcon = if (isSelected) {
                        { Icon(Icons.Rounded.Check, contentDescription = null, tint = ElectricCyan) }
                    } else null,
                    onClick = {
                        expanded = false
                        onSelect(preset)
                    },
                )
            }
        }
    }
}

@Composable
private fun VoiceTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    secret: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = MaterialTheme.typography.bodySmall) },
        placeholder = { Text(placeholder, color = TextSecondary.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall) },
        textStyle = MaterialTheme.typography.bodyMedium,
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier.fillMaxWidth(),
        colors = TextFieldDefaults.colors(
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = ElectricCyan,
            unfocusedIndicatorColor = StrokeGlass,
            focusedLabelColor = ElectricCyan,
            unfocusedLabelColor = TextSecondary,
        ),
    )
}
