package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProjectionSizeTest {
    @Test fun qishuiKeepsDensityAndSmallestWidthAcrossLandscapeResizes() {
        val full = PhoneProjectionSize(2708, 800, 213)
        val card = PhoneProjectionSize(693, 653, 267)
        for (cardFirst in listOf(true, false)) {
            val panes = MusicPaneSizes(QISHUI_PACKAGE)
            val first = if (cardFirst) card else full
            assertEquals(first, panes.resolve(first, cardFirst))
            // The first visit to the other pane supplies its actual view dimensions.
            val paired = panes.resolve(if (cardFirst) full else card, !cardFirst)
            repeat(12) {
                val large = panes.resolve(full, false)
                val small = panes.resolve(card, true)
                assertEquals(paired, if (cardFirst) large else small)
                assertEquals(large.dpi, small.dpi)
                assertEquals(large.height, small.height)
                assertEquals(full.width, large.width)
                assertEquals(full.height, large.height)
                assertTrue(kotlin.math.abs(small.width * card.height - small.height * card.width) <= card.height)
                assertTrue(kotlin.math.abs(small.height * 160 / small.dpi - card.height * 160 / card.dpi) <= 1)
            }
        }
    }

    @Test fun qishuiUsesMeasuredPaneDimensionsOnlyWithinOneProjection() {
        val full = PhoneProjectionSize(2708, 800, 213)
        val panes = MusicPaneSizes(QISHUI_PACKAGE)
        panes.resolve(full, false)
        val tiny = PhoneProjectionSize(240, 220, 120)
        panes.resolve(PhoneProjectionSize(693, 653, 267), true)
        assertEquals(tiny, panes.resolve(tiny, false))
        val next = MusicPaneSizes(QISHUI_PACKAGE)
        assertEquals(full, next.resolve(full, false))
        val ultraWide = PhoneProjectionSize.musicCard(4096, 216, 1f)
        assertEquals(ultraWide, next.resolve(ultraWide, true))
        assertEquals(120, next.resolve(full, false).dpi)
    }

    @Test fun stableMusicBufferRespectsLimitsAspectAndTouchAndDoesNotChangeOtherOwners() {
        val full = PhoneProjectionSize(2708, 800, 213)
        for (card in listOf(PhoneProjectionSize(1108, 384, 170), PhoneProjectionSize(384, 1108, 170))) {
            val panes = MusicPaneSizes(QISHUI_PACKAGE)
            panes.resolve(full, false)
            val small = panes.resolve(card, true)
            val large = panes.resolve(full, false)
            assertEquals(large.dpi, small.dpi)
            assertEquals(large.height, minOf(small.width, small.height))
            assertTrue(maxOf(small.width, small.height) <= 2048)
            assertTrue(large.width <= full.width && large.height <= full.height)
            assertTrue(large.height * 160 >= 360 * small.dpi)
            assertTrue(kotlin.math.abs(large.width * full.height - large.height * full.width) <= full.height)
            val fitted = small.fitRegion(card.width, card.height)
            val region = ProjectionRegion(0, 0, small.width, small.height)
            assertEquals(small.width - 1, region.sourceX(fitted.width - .01f, fitted.width))
            assertEquals(small.height - 1, region.sourceY(fitted.height - .01f, fitted.height))
            for (unaffected in listOf(MusicPaneSizes("com.tencent.qqmusic"), MusicPaneSizes("com.ss.android.ugc.aweme"))) {
                assertEquals(full, unaffected.resolve(full, false))
                assertEquals(card, unaffected.resolve(card, true))
                assertEquals(full, unaffected.resolve(full, false))
            }
        }
    }

    @Test fun identicalGeometryDoesNotConflateTwoWindowAttachments() {
        val size = PhoneProjectionSize(480, 640, 200)
        val crop = ProjectionRegion(10, 0, 470, 640)
        val retired = MediaCardProjection.WindowViewport(size, crop, fit = true)
        val fresh = MediaCardProjection.WindowViewport(size, crop, fit = true)
        val updates = kotlinx.coroutines.flow.MutableStateFlow(retired)
        updates.value = fresh
        org.junit.Assert.assertSame(fresh, updates.value)
    }

    private val phone = PhoneProjectionSize(1200, 2600, 480)

    @Test fun expandedRegionUsesFullAvailableHeight() {
        assertEquals(480 to 1040, phone.fit(2000, 1040))
    }

    @Test fun narrowCardUsesFullAvailableWidth() {
        assertEquals(360 to 780, phone.fit(360, 1040))
    }

    @Test fun expandedDisplayMatchesItsCanvasAndExposesTabletWidth() {
        assertEquals(PhoneProjectionSize(2200, 800, 213), phone.expanded(2200, 800))
        assertEquals(PhoneProjectionSize(600, 1000, 160), phone.expanded(600, 1000))
    }

    @Test fun musicCardFollowsEffectiveHomeDensityUntilControlsWouldBeClipped() {
        assertEquals(PhoneProjectionSize(450, 690, 160), PhoneProjectionSize.musicCard(450, 690, 1f))
        assertEquals(PhoneProjectionSize(450, 690, 200), PhoneProjectionSize.musicCard(450, 690, 1.5f))
        assertEquals(PhoneProjectionSize(720, 420, 186), PhoneProjectionSize.musicCard(720, 420, 2f))
        assertEquals(PhoneProjectionSize(720, 420, 120), PhoneProjectionSize.musicCard(720, 420, .5f))
        assertEquals(PhoneProjectionSize(1600, 1700, 640), PhoneProjectionSize.musicCard(1600, 1700, 5f))
    }

    @Test fun musicCardScalesDensityWithTheBufferAndProtectsBothDimensions() {
        assertEquals(PhoneProjectionSize(270, 480, 120), PhoneProjectionSize.musicCard(180, 320, 1.5f))
        assertEquals(PhoneProjectionSize(2048, 1024, 160), PhoneProjectionSize.musicCard(4096, 2048, 2f))
        for (w in listOf(100, 269, 270, 800, 2049, 4096)) {
            for (h in listOf(180, 270, 480, 2048, 3072)) {
                val card = PhoneProjectionSize.musicCard(w, h, 2f)
                assertTrue(maxOf(card.width, card.height) <= 2048)
                assertTrue(minOf(card.width, card.height) * 160 >= 360 * card.dpi)
            }
        }
    }

    @Test fun extremeAspectCardRejectsPaddingAndMapsTheFittedWindowCenter() {
        val card = PhoneProjectionSize.musicCard(4096, 216, 1f)
        val window = MediaCardProjection.WindowViewport(card, null, fit = true)
        val fitted = requireNotNull(window.fitRegion(4096, 216))
        assertFalse(fitted.contains(0f, 108f))
        assertTrue(fitted.contains(2048f, 108f))
        val source = ProjectionRegion(0, 0, card.width, card.height)
        assertEquals(1024, source.sourceX(2048f - fitted.left, fitted.width))
        assertEquals(135, source.sourceY(108f - fitted.top, fitted.height))
    }

    @Test fun musicCardFitsTheActualAppWindowAndMapsTouchesIntoThatCrop() {
        val source = PhoneProjectionSize(450, 690, 200)
        val appBounds = ProjectionRegion(45, 25, 405, 665)
        val viewport = MediaCardProjection.WindowViewport(source, appBounds, fit = true)
        val fitted = viewport.fitRegion(450, 690)!!
        assertEquals(ProjectionRegion(31, 0, 419, 690), fitted)
        assertFalse(fitted.contains(30f, 100f))
        assertEquals(225, appBounds.sourceX(225f - fitted.left, fitted.width))
        assertEquals(345, appBounds.sourceY(345f - fitted.top, fitted.height))
    }

    @Test fun weChatFloatingWindowKeepsPhoneDpiAndLogicalSizeOnReturn() {
        val requested = PhoneProjectionSize(1033, 610, 267)
        val actual = requested.forApp(ProjectionApps.WECHAT_PACKAGE, phone.dpi, card = true)
        assertEquals(PhoneProjectionSize(1857, 1097, 480), actual)
        val source = ProjectionRegion(0, 0, actual.width, actual.height)
        val fit = actual.fitRegion(1033, 610)
        assertEquals(0, source.sourceX(0f, fit.width))
        assertEquals(1856, source.sourceX(fit.width - .01f, fit.width))
        assertEquals(1096, source.sourceY(fit.height - .01f, fit.height))
        assertEquals(requested, requested.forApp("com.tencent.qqmusic", phone.dpi, card = true))
        assertEquals(requested, requested.forApp("com.tencent.mm.other", phone.dpi, card = true))
    }

    @Test fun weChatTabletFallbackAndNewCardStayAtTheSamePhoneDensity() {
        for (dpi in listOf(320, 400, 480, 560, 640)) {
            val tablet = PhoneProjectionSize.WECHAT_TABLET.forApp("com.tencent.mm", dpi, false)
            val landscape = phone.expanded(2732, 800).forApp("com.tencent.mm", dpi, false)
            val card = PhoneProjectionSize.musicCard(900, 600, 1.5f).forApp("com.tencent.mm", dpi, true)
            for (target in listOf(tablet, landscape, card)) {
                assertEquals(dpi, target.dpi)
                assertTrue(target.width <= 3584 && target.height <= 1800)
            }
            assertTrue(card.width <= 2048)
            assertEquals(card, card.forApp("com.tencent.mm", dpi, true))
            assertEquals(3584f / 1800f, tablet.width.toFloat() / tablet.height, .001f)
        }
    }

    @Test fun weChatAppliesBufferLimitsEvenAtPhoneDensityAndAfterRounding() {
        for ((w, h) in listOf(5120 to 2160, 2160 to 5120, 4096 to 4096, 4096 to 700)) {
            val requested = PhoneProjectionSize(w, h, phone.dpi)
            val actual = requested.forApp("com.tencent.mm", phone.dpi, false)
            assertEquals(phone.dpi, actual.dpi)
            assertTrue(maxOf(actual.width, actual.height) <= 3584)
            assertTrue(actual.width * actual.height <= 3584 * 1800)
            assertEquals(actual, actual.forApp("com.tencent.mm", phone.dpi, false))
            assertEquals(requested, requested.forApp("com.tencent.qqmusic", phone.dpi, false))
        }
    }

    @Test fun weChatTabletFitsAndCentersWithinWideReceiverCanvas() {
        val region = PhoneProjectionSize(3584, 1800, 400).fitRegion(2761, 800)
        assertEquals(ProjectionRegion(584, 0, 2177, 800), region)
        assertEquals(1593, region.width)
        assertEquals(800, region.height)
        assertFalse(region.contains(583f, 20f))
        assertTrue(region.contains(584f, 20f))
        assertTrue(region.contains(2176f, 799f))
        assertFalse(region.contains(2177f, 20f))
    }

    @Test fun smallAndUltrawideCropsMapBothEdgesAndRejectBars() {
        for ((w, h) in listOf(157 to 239, 4096 to 216, 732 to 628)) {
            val size = PhoneProjectionSize.musicCard(w, h, 1.67f)
            val crop = ProjectionRegion(19, 7, size.width - 20, size.height - 8)
            val fit = requireNotNull(MediaCardProjection.WindowViewport(size, crop, true).fitRegion(w, h))
            assertFalse(fit.contains(fit.left - .1f, fit.top.toFloat()))
            assertFalse(fit.contains(fit.right.toFloat(), fit.bottom - .1f))
            assertTrue(fit.contains(fit.left.toFloat(), fit.top.toFloat()))
            assertEquals(crop.left, crop.sourceX(0f, fit.width))
            assertEquals(crop.top, crop.sourceY(0f, fit.height))
            assertEquals(crop.right - 1, crop.sourceX(fit.width - .01f, fit.width))
            assertEquals(crop.bottom - 1, crop.sourceY(fit.height - .01f, fit.height))
        }
    }
}
