package io.github.hypercar.ui.components

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroHeaderLayoutTest {
    // HomeScreen has 16 dp outer padding and GlassPanel has 20 dp inner padding per side.
    private fun header(screen: Int, fontScale: Float = 1f, toggle: Boolean = true) =
        HeroHeaderLayout((screen - 72 - if (toggle) 52 else 0).dp, fontScale)

    @Test fun smallPhonesKeepRoomForTheNameStatusAndTimerBesideTheIcon() {
        for (screen in 320..390) {
            val layout = header(screen)
            assertTrue(layout.textWidth >= 136.dp)
            assertEquals((screen - 124).toFloat(),
                (layout.diameter + layout.gap + layout.textWidth).value, 0.01f)
            assertTrue(layout.diameter in 44.dp..88.dp)
            assertTrue(layout.timerSize.value in 14f..18f)
        }
    }

    @Test fun shortNamesStayFullSizeAndLongNamesHaveAReadableMinimum() {
        val layout = header(320)
        val minimum = 16f / 22f
        assertEquals(1f, layout.fitScale(minimum) { 110.dp })
        val scale = layout.fitScale(minimum) { 175.dp * it }
        assertTrue(scale in minimum..1f && 175.dp * scale <= layout.textWidth - 2.dp)
        assertEquals(16f, layout.fitScale(minimum) { 600.dp * it } * 22f, 0.01f)
    }

    @Test fun titleFitChecksNonlinearScalingAndLeavesRoundingRoom() {
        val layout = header(320, 1.8f)
        fun measured(scale: Float) = (100f + 85f * scale * scale).dp
        val scale = layout.fitScale(0.55f, ::measured)
        assertTrue(measured(scale) <= layout.textWidth - 2.dp)
        assertTrue(measured(scale + 0.04f) > layout.textWidth - 2.dp)
    }

    @Test fun largeTextAndHundredMinuteTimersStayBesideTheIconAndClearOfTheSwitch() {
        val before = formatDuration(5_999_000)
        val after = formatDuration(6_000_000)
        assertEquals("99:59", before)
        assertEquals("100:00", after)
        for (screen in listOf(320, 340, 360, 390)) {
            for (font in listOf(1f, 1.3f, 1.5f, 2f)) {
                val layout = header(screen, font)
                for (duration in listOf(before, after, "1000:00")) {
                    // Five full-width characters plus fixed-width digits and tracking.
                    fun measure(scale: Float) = layout.statusGap +
                        ((5 * 13.1f + duration.length * (layout.timerSize.value * .61f + .6f)) * font * scale).dp
                    val scale = layout.fitScale(12f / (13f * font), ::measure)
                    assertTrue(scale in 0f..1f)
                    assertTrue(layout.diameter + layout.gap + measure(scale) + 4.dp + 48.dp <= (screen - 72).dp)
                }
            }
        }
    }

    @Test fun narrowLandscapeAndLongTranslationsDoNotShrinkBelowTheMinimum() {
        val layout = HeroHeaderLayout(148.dp, 2f)
        val minimum = 12f / 26f
        assertEquals(minimum, layout.fitScale(minimum) { 430.dp * it })
        assertTrue(layout.textWidth >= 90.dp)
        assertTrue(layout.textWidth < 430.dp * minimum)
    }

    @Test fun largeTextGetsMoreSpaceAndWideCardsRetainTheirOriginalArtwork() {
        assertTrue(header(360, 1.4f).textWidth > header(360).textWidth)
        for (layout in listOf(header(400), header(350, toggle = false))) {
            assertEquals(88.dp, layout.diameter)
            assertEquals(18.dp, layout.gap)
            assertEquals(18.sp, layout.timerSize)
        }
    }
}
