package io.github.hypercar.carui

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

private val LocalCarStringResources = compositionLocalOf<Resources?> { null }

/** A Presentation has a separate window configuration. Keep projection windows and input
 * contexts stable and resolve our text with the application locale on both home outputs. */
@Composable
internal fun ProvideCarStringResources(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext
    var appLocales by remember(app) { mutableStateOf(app.resources.configuration.locales) }
    DisposableEffect(app) {
        val observer = object : ComponentCallbacks {
            override fun onLowMemory() = Unit
            override fun onConfigurationChanged(newConfig: Configuration) { appLocales = newConfig.locales }
        }
        app.registerComponentCallbacks(observer)
        appLocales = app.resources.configuration.locales
        onDispose { app.unregisterComponentCallbacks(observer) }
    }
    val resources = remember(app, appLocales) {
        app.createConfigurationContext(Configuration().apply { setLocales(appLocales) }).resources
    }
    CompositionLocalProvider(LocalCarStringResources provides resources, content = content)
}

@Composable
internal fun carStringResources(): Resources = LocalCarStringResources.current ?: run {
    LocalConfiguration.current
    LocalContext.current.resources
}

@Composable
internal fun carString(@StringRes id: Int, vararg args: Any): String =
    if (args.isEmpty()) carStringResources().getString(id) else carStringResources().getString(id, *args)

/** Keep the resource and its arguments until the active car display renders it. */
internal class CarUiText(@StringRes val id: Int, private vararg val args: Any) {
    fun resolve(context: Context): String = resolve(context.resources)

    @Composable fun localized(): String = resolve(carStringResources())

    private fun resolve(resources: Resources): String {
        if (args.isEmpty()) return resources.getString(id)
        return resources.getString(id, *args.map { if (it is CarUiText) it.resolve(resources) else it }.toTypedArray())
    }
}

internal class CarUiTextError(val uiText: CarUiText, context: Context?, diagnostic: String? = null) :
    IllegalStateException(diagnostic ?: context?.let(uiText::resolve))

internal fun Throwable.asCarUiText(@StringRes fallback: Int): CarUiText =
    (this as? CarUiTextError)?.uiText ?: CarUiText(fallback)
