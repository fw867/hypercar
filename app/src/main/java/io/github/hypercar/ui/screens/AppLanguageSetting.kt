package io.github.hypercar.ui.screens

import android.app.LocaleConfig
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import io.github.hypercar.R
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel

@Composable
internal fun AppLanguageSetting() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val manager = context.getSystemService(LocaleManager::class.java)
    val systemLabel = stringResource(R.string.language_system)
    val configuration = LocalConfiguration.current
    val options = remember(context, systemLabel) {
        buildList {
            add("" to systemLabel)
            val supported = LocaleConfig(context).supportedLocales ?: return@buildList
            for (index in 0 until supported.size()) {
                val locale = supported[index]
                val tag = locale.toLanguageTag()
                val label = if (tag == "zh-Hans") "简体中文" else locale.getDisplayName(locale)
                add(tag to label)
            }
        }
    }
    val requested = manager.applicationLocales.takeUnless { it.isEmpty }?.get(0)
    val currentTag = options.firstOrNull { (tag, _) ->
        requested != null && tag.isNotEmpty() &&
            LocaleList.matchesLanguageAndScript(requested, Locale.forLanguageTag(tag))
    }?.first.orEmpty()
    var selected by remember(currentTag, configuration) { mutableStateOf(currentTag) }
    SectionLabel(stringResource(R.string.language_setting))
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        AdaptiveChoiceGroup(options, selected, onSelect = { tag ->
            manager.applicationLocales = LocaleList.forLanguageTags(tag)
            selected = tag
        }, labelStyle = MaterialTheme.typography.labelMedium)
    }
}
