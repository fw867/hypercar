package io.github.hypercar.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassPolicyTest {
    @Test fun android12AndSoftwareCanvasesSkipRuntimeShaders() {
        assertFalse(useGlassShaders(31, true))
        assertFalse(useGlassShaders(32, true))
        assertFalse(useGlassShaders(33, false))
        assertTrue(useGlassShaders(33, true))
        assertNull(glassOrNull<Unit> { throw IllegalArgumentException("unsupported shader") })
    }

    @Test fun springOvershootAndSettlingCannotKeepAnIdleLensActive() {
        assertEquals(0f, lensStrength(-0.05f), 0f)
        assertEquals(0f, lensStrength(0.02f), 0f)
        assertEquals(0.5f, lensStrength(0.5f), 0f)
        assertEquals(1f, lensStrength(1.05f), 0f)
    }

    @Test fun tinyMovesLeaveClicksToSelectableAndHorizontalDragStaysCaptured() {
        assertEquals(TabGesture.Tap, TabGesture.Tap.advance(8f, 2f, 8f, true, true))
        val drag = TabGesture.Tap.advance(-10f, 2f, 8f, true, true)
        assertEquals(TabGesture.Drag, drag)
        assertEquals(drag, drag.advance(0f, 0f, 8f, true, true))
    }

    @Test fun verticalExitOrAnotherPointerCannotCommitAfterReentry() {
        val cancelled = listOf(
            TabGesture.Tap.advance(15f, 20f, 8f, true, true),
            TabGesture.Drag.advance(400f, 100f, 8f, false, true),
            TabGesture.Drag.advance(400f, 0f, 8f, true, false),
        )
        for (state in cancelled) {
            assertEquals(TabGesture.Cancel, state)
            assertEquals(state, state.advance(100f, 0f, 8f, true, true))
        }
    }

    @Test fun visualSlotsMatchLogicalTabsInBothDirections() {
        assertEquals(0, logicalTab(-1, 4, false))
        assertEquals(3, logicalTab(4, 4, false))
        assertEquals(3, logicalTab(0, 4, true))
        assertEquals(0, logicalTab(3, 4, true))
        for (tab in 0..3) assertEquals(tab, logicalTab(logicalTab(tab, 4, true), 4, true))
    }
}
