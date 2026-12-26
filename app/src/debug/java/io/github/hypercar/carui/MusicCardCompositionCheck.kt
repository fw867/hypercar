@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package io.github.hypercar.carui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.LayoutNode
import androidx.compose.ui.node.UiApplier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.Dispatchers

/** Headless Android regression for #520. No Activity, media session or display required.
 * Run with CLASSPATH=<debug.apk> app_process / io.github.hypercar.carui.MusicCardCompositionCheck
 */
internal object MusicCardCompositionCheck {
    @JvmStatic fun main(args: Array<String>) {
        val tree = LayoutNode()
        val recomposer = Recomposer(Dispatchers.Unconfined)
        val composition = ControlledComposition(UiApplier(tree), recomposer)
        val config = object : ViewConfiguration {
            override val longPressTimeoutMillis = 500L
            override val doubleTapTimeoutMillis = 300L
            override val doubleTapMinTimeMillis = 30L
            override val touchSlop = 5f
        }
        val bitmap = Bitmap.createBitmap(14, 14, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        var cover: Bitmap? = bitmap
        var generation = 0
        var active = true
        var showExpand = true
        var showLyrics = false
        var night = false
        var tones: CoverContrast? = null
        var transitions = 0
        try {
            bitmap.eraseColor(Color.BLACK)
            second.eraseColor(Color.BLACK)
            generation = bitmap.generationId
            composition.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalLayoutDirection provides LayoutDirection.Ltr,
                    LocalViewConfiguration provides config) {
                    Box {
                        tones = MusicCardBackdrop(cover, generation, lyrics = showLyrics, themeDark = night)
                        // Same node counts as header/title + transport controls or idle hint,
                        // gap and picker. The app button can change independently of playback.
                        Column {
                            Box(Modifier)
                            Box { if (showLyrics) Box(Modifier) }
                            if (active) { Box(Modifier); Box(Modifier) }
                            else { Box(Modifier); Box(Modifier); Box(Modifier) }
                        }
                        if (showExpand) Box(Modifier)
                    }
                }
            }
            val root = tree.children.single()
            val backdrop = root.children[0]
            val controls = root.children[1]
            fun verify(
                image: Bitmap?, dark: Boolean, available: Boolean = true, expand: Boolean = available,
                lyrics: Boolean = false, themeDark: Boolean = false,
            ) {
                transitions++
                cover = image
                if (image == null) generation = 0 else if (!image.isRecycled) generation = image.generationId
                active = available
                showExpand = expand
                showLyrics = lyrics
                night = themeDark
                composition.invalidateAll()
                composition.recompose()
                composition.applyChanges()
                composition.applyLateChanges()
                composition.changesApplied()
                composition.verifyConsistent()
                check(tree.children.single() === root)
                check(root.children.size == if (expand) 3 else 2)
                check(root.children[0] === backdrop && root.children[1] === controls) {
                    "Card nodes replaced at transition $transitions"
                }
                check(backdrop.children.size == if (image?.isRecycled == false) 1 else 0)
                check(controls.children.size == if (available) 4 else 5)
                check(controls.children[1].children.size == if (lyrics) 1 else 0)
                check(tones == CoverContrast(dark, dark)) { "Unexpected contrast $tones at transition $transitions" }
            }
            // Preserve the original session loss and in-place bitmap update sequence.
            repeat(1_000) { i ->
                val available = i % 3 != 0
                val dark = i % 3 == 1
                bitmap.eraseColor(if (dark) Color.BLACK else Color.WHITE)
                verify(bitmap.takeIf { available }, dark, available)
            }
            // A -> B without going idle, lyrics, late artwork, then session destruction
            // while an app is still selected. Only the two synthetic covers are used.
            bitmap.eraseColor(Color.WHITE)
            repeat(32) {
                verify(bitmap, dark = false)
                verify(second, dark = true)
                verify(second, dark = true, lyrics = true)
                verify(second, dark = true, expand = false, lyrics = true)
                verify(null, dark = false, expand = false)
                verify(null, dark = true, themeDark = true)
                verify(bitmap, dark = false, themeDark = true)
                verify(null, dark = false, available = false, expand = true)
                verify(second, dark = true, expand = false)
                verify(null, dark = false, available = false)
            }
            // A player can release the same cover before its new metadata arrives.
            // Keep the generation unchanged to exercise the cached artwork as well.
            verify(second, dark = true)
            second.recycle()
            verify(second, dark = false, lyrics = true)
            verify(null, dark = false)
            verify(second, dark = true, themeDark = true)
            verify(bitmap, dark = false)
        } finally {
            composition.dispose()
            recomposer.cancel()
            if (!second.isRecycled) second.recycle()
            bitmap.recycle()
        }
        check(tree.children.isEmpty()) { "Card nodes survived disposal" }
        println("MusicCardCompositionCheck: $transitions transitions passed")
    }
}
