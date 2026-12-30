package io.github.hypercar.carui

import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProjectedCardFrameTest {
    @get:Rule val compose = createComposeRule()
    private val actions = mutableListOf<String>()
    private val touches = mutableListOf<Pair<Int, Offset>>()
    private val limits = mutableStateOf(UiLimits())
    private val owner = mutableStateOf(Any())

    private fun showCard(pkg: String = "com.phoenix.read", automatic: Boolean = false) {
        val app = MusicApps.Entry(pkg, "A very long application name", null)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(320.dp, 200.dp).testTag("card")) {
                        ProjectedCardFrame(owner.value, app, automatic, limits.value, false, remember { FocusRequester() },
                            onOpenPicker = { actions += "switch" }, onExpand = { actions += "expand" },
                            onClose = { actions += "close" }) { hidden ->
                            // Keep the same interop boundary as the production TextureView.
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { context ->
                                    View(context).apply {
                                        setOnTouchListener { _, event ->
                                            touches += event.actionMasked to Offset(event.x, event.y)
                                            true
                                        }
                                    }
                                },
                                update = { it.isEnabled = !hidden },
                            )
                        }
                    }
                }
            }
        }
    }

    @Test fun gradientPassesGesturesToVideoAtOriginalCoordinatesOnlyOutsideControls() {
        showCard()
        compose.onNodeWithTag("card").performTouchInput {
            click(Offset(24f, 24f))
            click(Offset(248f, 24f))
            click(Offset(296f, 24f))
            click(Offset(180f, 24f))
            click(Offset(24f, 60f))
            down(Offset(180f, 12f))
            moveTo(Offset(296f, 24f))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf("switch", "expand", "close"), actions)
            assertEquals(listOf(Offset(180f, 24f), Offset(24f, 60f), Offset(180f, 12f)),
                touches.filter { it.first == MotionEvent.ACTION_DOWN }.map { it.second })
            assertEquals(MotionEvent.ACTION_UP to Offset(296f, 24f), touches.last())
        }
    }

    @Test fun releasingAnOldPressCannotOperateTheReplacementProjection() {
        showCard()
        val card = compose.onNodeWithTag("card")
        for (x in listOf(24f, 248f, 296f)) {
            card.performTouchInput { down(Offset(x, 24f)) }
            compose.runOnIdle { owner.value = Any() }
            card.performTouchInput { up() }
        }
        card.performTouchInput { click(Offset(296f, 24f)) }
        compose.runOnIdle {
            assertEquals(listOf("close"), actions)
            assertTrue(touches.isEmpty())
        }
    }

    @Test fun restrictionKeepsCloseButBlocksVideoAndExpansionUntilReleased() {
        showCard()
        compose.runOnIdle { limits.value = UiLimits(true, setOf("musicLists")) }
        compose.onNodeWithTag("card").performTouchInput {
            click(Offset(24f, 24f))
            click(Offset(180f, 24f))
            click(Offset(248f, 24f))
            click(Offset(296f, 24f))
        }
        compose.runOnIdle {
            assertEquals(listOf("close"), actions)
            assertTrue(touches.isEmpty())
            limits.value = UiLimits()
        }
        compose.onNodeWithTag("card").performTouchInput { click(Offset(180f, 24f)) }
        compose.runOnIdle { assertEquals(MotionEvent.ACTION_DOWN to Offset(180f, 24f), touches.first()) }
    }

    @Test fun musicRetainsItsSeparateHeaderAndOriginalInputOrigin() {
        showCard(pkg = "com.tencent.qqmusic")
        compose.onNodeWithTag("card").performTouchInput {
            click(Offset(180f, 24f))
            click(Offset(180f, 64f))
        }
        compose.runOnIdle {
            assertEquals(listOf("switch"), actions)
            assertEquals(MotionEvent.ACTION_DOWN to Offset(180f, 20f), touches.first())
        }
    }
}
