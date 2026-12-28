package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.settings.InstrumentCrop
import io.github.hypercar.spike.InstrumentMapCapture
import org.junit.Assert.*
import org.junit.Test
import java.nio.IntBuffer

class ClusterMapLayoutTest {
    private val view = DisplayRect(0, 0, 1920, 900)
    private val safe = DisplayRect(514, 192, 612, 526)
    private val layout = ClusterMapLayout(view, safe)

    private fun InstrumentMapCapture.projectX(x: Float) = (x - left) * 1920f / width
    private fun InstrumentMapCapture.projectY(y: Float) = (y - top) * 900f / height

    @Test fun narrowAxisPositionsTheMapWithoutShrinkingTheViewOrDrawingAnUnreadablePrompt() {
        val bounds = DisplayRect(41, 53, 1088, 480)
        val strip = DisplayRect(bounds.x + 534, bounds.y + 72, 8, 368)
        val narrow = ClusterMapLayout(bounds, strip)
        assertFalse(narrow.showGuidanceOverlay)
        assertTrue(ClusterMapLayout(bounds, strip.copy(x = bounds.x + 286, width = 504)).showGuidanceOverlay)
        for (guidance in listOf(false, true)) {
            val crop = checkNotNull(narrow.capture(2736, 800, guidance))
            assertEquals(1813, crop.width)
            assertEquals(800, crop.height)
            val focus = if (guidance) 1710f else 1368f
            assertEquals(538f, (focus - crop.left) * bounds.width / crop.width, 1f)
        }
    }

    @Test fun bothMapCardsPlaceSourceCenterAboveThePromptWithoutShrinkingTheBackground() {
        val carWith = checkNotNull(layout.capture(1927, 766, fullscreenGuidance = false))
        assertEquals(820f, carWith.projectX(963.5f), 1f)
        assertEquals(1634 * 766 * 4, carWith.byteCount)
        val home = checkNotNull(layout.capture(1806, 695, fullscreenGuidance = false))
        assertEquals(820f, home.projectX(903f), 1f)
        assertEquals(1482 * 695 * 4, home.byteCount)
    }

    @Test fun wideGuidanceCentersTheMapBesideTheDirectionsPanelAndCruiseRestoresTheWholeMapCenter() {
        val guidance = checkNotNull(layout.capture(2736, 800, fullscreenGuidance = true))
        assertEquals(820f, guidance.projectX(1710f), 1f)
        assertEquals(1706 * 800 * 4, guidance.byteCount)
        val cruise = checkNotNull(layout.capture(2736, 800, fullscreenGuidance = false))
        assertEquals(820f, cruise.projectX(1368f), 1f)
    }

    @Test fun measuredUcarMarkerCentersOnBothSurfacesInCruiseAndGuidance() {
        // WinPlay: measured on the source, independently of the crop calculation.
        fun check(width: Int, height: Int, active: Boolean, markerX: Float, markerY: Float) {
            val inset = layout.phoneUCarInset(width, height, 280, active, splitCard = width == 1792)
            val plan = checkNotNull(layout.capture(width, height, active, active, inset))
            val fit = layout.placement(plan, width, height, active, active, inset)
            val left = plan.left + plan.width / 2f - (view.width / 2f + fit.offsetX) / fit.scale
            val top = plan.top + plan.height / 2f - (view.height / 2f + fit.offsetY) / fit.scale
            assertEquals(820f, (markerX - left) * fit.scale, 2f)
            assertEquals(view.height * markerY / height, (markerY - top) * fit.scale, 3f)
            assertTrue(left >= -.001f && left + view.width / fit.scale <= width + .001f)
            assertTrue(top >= -.001f && top + view.height / fit.scale <= height + .001f)
            assertEquals(fit.scale, fit.canvasScale(view, plan.width, plan.height), .0001f)
            if (width == 2732) assertEquals(1f, fit.zoom, 0f)
        }
        check(1792, 701, false, 1117f, 491f)
        check(2732, 800, false, 1587f, 560f)
        check(2732, 800, true, 1712f, 576f)
        check(1792, 701, true, 1241f, 504f)
        check(1792, 695, true, 1241f, 500f)
        check(1792, 695, false, 1117f, 487f)
    }

    @Test fun narrowSplitAndWideCarPlusUseDifferentAnchorsWithoutChangingFullscreen() {
        fun check(w: Int, h: Int, active: Boolean, inset: Float, markerX: Float) {
            val plan = requireNotNull(layout.capture(w, h, active, active, inset))
            val fit = layout.placement(plan, w, h, active, active, inset)
            val x = (markerX - plan.left - plan.width / 2f) * fit.scale + fit.offsetX + view.width / 2f
            assertEquals(820f, x, 2f)
            assertTrue(plan.left >= 0 && plan.left + plan.width <= w)
        }
        for (active in listOf(false, true)) {
            val split = layout.phoneUCarInset(1735, 707, 280, active, splitCard = true)
            val full = layout.phoneUCarInset(1735, 707, 280, active)
            assertTrue(split < full)
            check(1735, 707, active, split, if (active) 1201f else 1081f)
            val plus = layout.carPlusInset(2662, 812, 280, active)
            assertEquals(full, plus, 0f)
            check(2662, 812, active, plus, if (active) 1676f else 1552f)
            assertEquals(0f, layout.carPlusInset(1280, 720, 280, active), 0f)
            assertTrue(layout.carPlusInset(1510, 754, 280, active) <= 2f)
            assertEquals(0f, ClusterMapLayout(view, view).carPlusInset(2662, 812, 280, active), 0f)
        }
    }

    @Test fun carWithCentersBothMapsAtOneTimesWithoutExposingEdges() {
        fun check(w: Int, h: Int, dpi: Int?, guiding: Boolean, marker: Float, full: Boolean = true, baidu: Boolean = true) {
            val region = InstrumentCrop.select(full)
            val provider = if (baidu) MapProvider.BAIDU else MapProvider.AMAP
            val inset = layout.carWithInset(w, h, region, provider, dpi, guiding)
            val plan = requireNotNull(layout.capture(w, h, false, false, inset))
            val fit = layout.placement(plan, w, h, false, false, inset, alignProjected = true)
            val x = (marker - plan.left - plan.width / 2f) * fit.scale + fit.offsetX + view.width / 2f
            assertEquals(820f, x, 2f)
            assertTrue(plan.left >= 0 && plan.left + plan.width <= w)
            assertTrue(plan.width * fit.scale >= view.width + 2f * kotlin.math.abs(fit.offsetX) - .01f)
            val fallback = requireNotNull(plan.fallback(w, h))
            val bh = (960f * h / w).toInt()
            val crop = requireNotNull(fallback.visibleCrop(960, bh))
            val legacyScale = fit.canvasScale(view, crop.width, crop.height)
            val legacyX = (marker * 960f / w - crop.x - crop.width / 2f) * legacyScale + fit.offsetX + 960f
            assertEquals(820f, legacyX, 4f)
        }
        check(2732, 800, 280, false, 1645f)
        check(2732, 800, 280, true, 1611f)
        check(2732, 800, null, false, 1587f, baidu = false)
        check(2732, 800, null, true, 1713f, baidu = false)
        check(1924, 766, 280, false, 1241f, full = false)
        check(1924, 766, 280, true, 962f, full = false)
        for (active in listOf(false, true)) {
            check(1924, 766, 336, active, 962f, full = false)
            check(1924, 766, null, active, 962f, full = false, baidu = false)
            check(1500, 766, null, active, 750f, full = false)
            for (region in InstrumentCrop.entries) {
                assertEquals(0f, layout.carWithInset(800, 1200, region, MapProvider.BAIDU, 336, active), 0f)
                assertEquals(0f, ClusterMapLayout(view, view).carWithInset(2732, 800, region, MapProvider.BAIDU, 336, active), 0f)
            }
        }
    }

    @Test fun projectedCardUsesWindowAspectRegardlessOfPixelScale() {
        assertEquals(InstrumentCrop.Full, InstrumentCrop.projected(1366, 400, 2732, 800))
        assertEquals(InstrumentCrop.Card, InstrumentCrop.projected(1924, 766, 2732, 800))
        assertEquals(InstrumentCrop.Card, InstrumentCrop.projected(962, 383, 2732, 800))
        assertEquals(InstrumentCrop.Full, InstrumentCrop.projected(1924, 766, 0, 0))
    }

    @Test fun manualTrimKeepsGenericGuidanceAndMovesBothWaysWhenCropIsPinned() {
        val base = layout.trimmedInset(2732, 1026, true, 0f, 0)
        assertEquals(683f, base, .01f)
        assertEquals(base - 27.32f, layout.trimmedInset(2732, 1026, true, 0f, -1), .01f)
        val centered = ClusterMapLayout(view, view)
        for (steps in listOf(-25, 0, 25)) {
            val plan = requireNotNull(centered.capture(1920, 900, false, trimSteps = steps))
            val fit = centered.placement(plan, 1920, 900, false, false, trimSteps = steps)
            assertEquals(960f, 960f + 1920f * steps / 200f * fit.scale + fit.offsetX, 1f)
            assertTrue(plan.width * fit.scale >= view.width + 2f * kotlin.math.abs(fit.offsetX) - .01f)
        }
    }

    @Test fun instrumentOffsetIsSharedByLayoutAndIndependentOfZoom() {
        assertEquals(listOf("cluster_card_x", "cluster_full_x"), InstrumentCrop.entries.map { it.key })
        assertEquals(InstrumentCrop.Card, InstrumentCrop.select(false))
        assertEquals(InstrumentCrop.Full, InstrumentCrop.select(true))
        for (provider in MapProvider.entries) for (full in listOf(false, true)) {
            val region = InstrumentCrop.select(full)
            val w = if (full) 2732 else 1924
            val h = if (full) 800 else 766
            for (scale in 4..19) for (guiding in listOf(false, true)) {
                val dpi = if (provider == MapProvider.BAIDU) maxOf(160, scale * 28) else null
                val base = layout.carWithInset(w, h, region, provider, dpi, guiding)
                if (full) assertEquals(layout.carWithInset(w, h, region, provider, 280, guiding), base, 0f)
                if (provider == MapProvider.GOOGLE || provider == MapProvider.YANDEX) assertEquals(0f, base, 0f)
                for (steps in -26..26) {
                    val plan = requireNotNull(layout.capture(w, h, false, guiding, base, steps))
                    val shift = layout.trimmedInset(w, w - plan.width, false, base, steps)
                    assertEquals(steps.coerceIn(-25, 25) * w / 100f, shift - base, .001f)
                    val fit = layout.placement(plan, w, h, false, guiding, base, alignProjected = true, trimSteps = steps)
                    assertTrue(plan.left >= 0 && plan.left + plan.width <= w)
                    assertTrue(plan.width * fit.scale >= view.width + 2f * kotlin.math.abs(fit.offsetX) - .01f)
                    assertTrue(plan.height * fit.scale >= view.height + 2f * kotlin.math.abs(fit.offsetY) - .01f)
                    val marker = (w + shift) / 2f
                    val x = view.width / 2f + (marker - plan.left - plan.width / 2f) * fit.scale + fit.offsetX
                    assertEquals("$provider $region $scale $guiding $steps", 820f, x, 1.1f)
                }
            }
        }
    }

    @Test fun carPlusAlignmentPaddingCannotChangeTheCenterOrJumpBetweenZoomLimits() {
        for (active in listOf(false, true)) {
            var previous: ClusterMapLayout.Placement? = null
            for (w in 1504..1512) {
                val inset = layout.carPlusInset(w, 754, 280, active)
                val plan = requireNotNull(layout.capture(w, 754, false, active, inset))
                val fit = layout.placement(plan, w, 754, false, active, inset, alignProjected = true)
                val x = (w / 2f - plan.left - plan.width / 2f) * fit.scale + fit.offsetX + view.width / 2f
                assertEquals(820f, x, 4f)
                previous?.let {
                    assertEquals(it.zoom, fit.zoom, .005f)
                    assertEquals(it.offsetY, fit.offsetY, 1f)
                }
                previous = fit
            }
        }
    }

    @Test fun carPlus565DiagnosticsUseTheDrawnCropAndSafeAxisForBothCapturePaths() {
        for ((w, h) in listOf(1510 to 754, 2662 to 812)) {
            for (active in listOf(false, true)) {
                val inset = layout.carPlusInset(w, h, 280, active)
                val plan = requireNotNull(layout.capture(w, h, false, active, inset))
                val fit = layout.placement(plan, w, h, false, active, inset, alignProjected = true)
                val fallback = requireNotNull(plan.fallback(w, h))
                for (legacy in listOf(false, true)) {
                    val bw = if (legacy) 960 else plan.width
                    val bh = if (legacy) (960f * h / w).toInt() else plan.height
                    val crop = if (legacy) requireNotNull(fallback.visibleCrop(bw, bh)) else null
                    val log = layout.projectedAlignment(plan, w, inset, fit, bw, bh, crop)
                    fun field(name: String) = log.substringAfter("$name=").substringBefore(' ').toFloat()
                    assertEquals(820f, field("targetX"), 0f)
                    assertEquals(820f, field("estimatedX"), if (legacy) 3f else 1f)
                    assertEquals(field("estimatedX") - 820f, field("residualX"), .001f)
                    assertEquals(fit.canvasScale(view, crop?.width ?: bw, crop?.height ?: bh), field("canvasScale"), 0f)
                    if (w == 1510) assertTrue(fit.offsetX < -130f)
                }
            }
        }
    }

    @Test fun onlyMeasuredLandscapeUCarUsesExtendedZoomAndNeverExposesAnEdge() {
        val plan = checkNotNull(layout.capture(1792, 695, true))
        assertEquals(1.04f, layout.placement(plan, 1792, 695, true, true).zoom, 0f)
        assertEquals(0f, layout.phoneUCarInset(1792, 695, null, true), 0f)
        assertEquals(0f, layout.phoneUCarInset(720, 1280, 280, true), 0f)
        assertEquals(0f, ClusterMapLayout(view, view).phoneUCarInset(1792, 695, 280, true), 0f)
        val distant = ClusterMapLayout(view, safe.copy(x = 0, width = 8))
        val inset = distant.phoneUCarInset(1400, 695, 280, true)
        val crop = checkNotNull(distant.capture(1400, 695, true, true, inset))
        val fit = distant.placement(crop, 1400, 695, true, true, inset)
        assertEquals(2.3f, fit.zoom, .001f)
        assertTrue(view.width + 2f * kotlin.math.abs(fit.offsetX) <= crop.width * fit.scale + .001f)
    }

    @Test fun splitPhoneUCarResizeCentersAtDifferentDensitiesWithoutZoomJumps() {
        for (dpi in listOf(120, 192, 240, 280)) for (active in listOf(false, true)) {
            var previous = 0f
            for (width in 1200..2800) {
                val inset = layout.phoneUCarInset(width, 695, dpi, active)
                val plan = checkNotNull(layout.capture(width, 695, active, active, inset))
                val fit = layout.placement(plan, width, 695, active, active, inset)
                val marker = width / 2f + minOf(width / 4f, (if (active) 197f else 126f) * dpi / 160f)
                val x = view.width / 2f + (marker - plan.left - plan.width / 2f) * fit.scale + fit.offsetX
                assertEquals("width=$width dpi=$dpi", 820f, x, 1f)
                if (previous > 0f) assertTrue("width=$width zoom=${fit.zoom}", kotlin.math.abs(fit.zoom - previous) < .004f)
                assertTrue(view.width + 2f * kotlin.math.abs(fit.offsetX) <= plan.width * fit.scale + .001f)
                previous = fit.zoom
            }
            assertEquals(1f, previous, 0f)
        }
    }

    @Test fun fallbackRoundingDoesNotChangeTheGuidanceCenterAtThePanelThreshold() {
        val plan = checkNotNull(layout.capture(2048, 720, fullscreenGuidance = true))
        assertEquals(512, plan.left)
        val adjacent = checkNotNull(layout.capture(2047, 720, fullscreenGuidance = true))
        assertEquals(511, adjacent.left)
        val fallback = checkNotNull(plan.fallback(2048, 720))
        for (height in listOf(337, 338)) {
            val crop = fallback.visibleCrop(960, height)
            assertEquals(DisplayRect(240, 0, 720, height), crop)
        }
    }

    @Test fun fallbackRejectsBlackMapEvenWhenThePanelAndRowMarginsAreVisible() {
        val plan = checkNotNull(layout.capture(2736, 800, fullscreenGuidance = true))
        val fallback = checkNotNull(plan.fallback(2736, 800))
        val crop = checkNotNull(fallback.visibleCrop(960, 281))
        assertEquals(DisplayRect(344, 0, 599, 281), crop)
        val pixels = IntBuffer.allocate(960 * 540)
        for (row in 0 until 281) {
            pixels.put(row * 960, -1)
            pixels.put(row * 960 + crop.x - 1, -1)
            pixels.put(row * 960 + crop.right, -1)
        }
        assertFalse(fallback.hasMapPixels(pixels, 960, 281))
        pixels.put(280 * 960 + crop.right - 1, -1)
        assertTrue(fallback.hasMapPixels(pixels, 960, 281))
        assertEquals(0, pixels.position())
    }

    @Test fun verticalFallbackIgnoresExcludedRowsButAcceptsMapVariationBetweenRows() {
        val plan = checkNotNull(layout.capture(1280, 960, fullscreenGuidance = false))
        val fallback = checkNotNull(plan.fallback(1280, 960))
        val crop = checkNotNull(fallback.visibleCrop(720, 540))
        val pixels = IntBuffer.allocate(720 * 540)
        pixels.put(crop.y * 720 - 1, -1)
        pixels.put(crop.bottom * 720, -1)
        assertFalse(fallback.hasMapPixels(pixels, 720, 540))
        for (x in 0 until 720) pixels.put(crop.y * 720 + x, -1)
        assertTrue(fallback.hasMapPixels(pixels, 720, 540))
    }

    @Test fun offsetViewsUseLocalCoordinatesAndNeverReadPastEitherEdge() {
        val shifted = ClusterMapLayout(view.copy(x = 100), safe.copy(x = 614))
        assertEquals(820f, checkNotNull(shifted.capture(2736, 800, false)).projectX(1368f), 1f)
        val left = ClusterMapLayout(view, safe.copy(x = 0))
        val right = ClusterMapLayout(view, safe.copy(x = 1308))
        assertEquals(80, checkNotNull(left.capture(2000, 900, false)).left)
        assertEquals(0, checkNotNull(right.capture(2000, 900, false)).left)
        val ordinary = checkNotNull(ClusterMapLayout(view, view).capture(2736, 800, true))
        assertEquals(960f, ordinary.projectX(1368f), 1f)
    }

    @Test fun verticalCropProtectsTheMapCenterAndLowerMarkerBandAndMatchesLegacyCapture() {
        val shifted = ClusterMapLayout(view.copy(y = 80), safe.copy(y = 272))
        for (guidance in listOf(false, true)) {
            val tall = checkNotNull(layout.capture(1280, 960, guidance))
            assertEquals(listOf(0, 1280, 600), listOf(tall.left, tall.width, tall.height))
            assertTrue(tall.projectY(480f) > layout.bannerBottom)
            // Lower marker positions seen on the card and in fullscreen guidance.
            for (y in listOf(667f, 687f)) {
                assertTrue(tall.projectY(y / 900f * 960) < safe.bottom - 16f)
            }
            assertEquals(tall.top, checkNotNull(shifted.capture(1280, 960, guidance)).top)
            val fallback = checkNotNull(tall.fallback(1280, 960))
            val crop = checkNotNull(fallback.visibleCrop(720, 540))
            assertEquals(tall.top / 960f, crop.y / 540f, .001f)
            assertEquals((tall.top + tall.height) / 960f, crop.bottom / 540f, .001f)
        }
    }

    @Test fun verticalCropHonorsSourceEdgesAndKeepsOrdinaryAndUncroppedMapsStable() {
        val high = ClusterMapLayout(view, DisplayRect(500, 0, 612, 400))
        val low = ClusterMapLayout(view, DisplayRect(500, 600, 612, 300))
        assertEquals(100, checkNotNull(high.capture(1280, 700, true)).top)
        assertEquals(0, checkNotNull(low.capture(1280, 700, false)).top)
        assertEquals(180, checkNotNull(ClusterMapLayout(view, view).capture(1280, 960, false)).top)
        assertEquals(0, checkNotNull(layout.capture(2736, 800, true)).top)
    }

    @Test fun portraitMapFollowsRouteStateEvenOnACardWithoutAGuidancePanel() {
        val card = checkNotNull(layout.capture(720, 1280, fullscreenGuidance = false, routeActive = true))
        val full = checkNotNull(layout.capture(720, 1280, fullscreenGuidance = true))
        val cruise = checkNotNull(layout.capture(720, 1280, fullscreenGuidance = false))
        assertEquals(card.top, full.top)
        assertTrue(card.top > cruise.top)
        assertEquals((safe.y + safe.bottom) / 2f, cruise.projectY(640f), 2f)
        assertTrue(card.projectY(1280 * .75f) in layout.bannerBottom..safe.bottom.toFloat())
        val whole = ClusterMapLayout(view, view)
        val wholeRoute = checkNotNull(whole.capture(720, 1280, fullscreenGuidance = false, routeActive = true))
        assertTrue(wholeRoute.projectY(1280 * .75f) in 0f..whole.bannerTop)
        assertEquals((1280 - wholeRoute.height) / 2, checkNotNull(whole.capture(720, 1280, false)).top)
    }

    @Test fun aNarrowStripDoesNotMoveTheVerticalAxisOrIntroduceCropJumps() {
        val bounds = DisplayRect(41, 53, 1088, 480)
        val wide = ClusterMapLayout(bounds, DisplayRect(327, 125, 504, 368))
        val narrow = ClusterMapLayout(bounds, DisplayRect(575, 125, 8, 368))
        for (active in listOf(false, true)) {
            var previous = -1
            for (height in 800..1350) {
                val normal = checkNotNull(wide.capture(960, height, false, active))
                val strip = checkNotNull(narrow.capture(960, height, true, active))
                assertEquals("height=$height active=$active", normal.top, strip.top)
                if (previous >= 0) assertTrue(kotlin.math.abs(normal.top - previous) <= 2)
                val y = (height * (if (active) .75f else .5f) - normal.top) * bounds.height / normal.height
                assertTrue(y in 72f..440f)
                previous = normal.top
            }
        }
        val tiny = ClusterMapLayout(bounds, DisplayRect(575, 260, 8, 16))
        val portrait = checkNotNull(tiny.capture(720, 1280, false, true))
        val y = (1280 * .75f - portrait.top) * bounds.height / portrait.height + bounds.y
        assertTrue(y in 260f..276f)
    }

    @Test fun portraitSourcesCanReachAnOffsetEightPixelAxisWithoutClippingOrShiftingTheCarVertically() {
        val bounds = DisplayRect(41, 53, 1088, 480)
        for (target in listOf(538, 550)) for (width in listOf(8, 504)) {
            val map = ClusterMapLayout(bounds, DisplayRect(bounds.x + target - width / 2, 125, width, 368))
            for (height in listOf(828, 829, 900, 1000)) for (active in listOf(false, true)) {
                val plan = checkNotNull(map.capture(800, height, false, active))
                val placement = map.placement(plan, 800, height, false, active)
                assertEquals(800, plan.width)
                assertEquals(target.toFloat(), bounds.width / 2f + placement.offsetX, .01f)
                assertTrue(placement.zoom in 1f..1.012f)
                val marker = height * (if (active) .75f else .5f) - plan.top - plan.height / 2f
                val base = maxOf(bounds.width.toFloat() / plan.width, bounds.height.toFloat() / plan.height)
                assertEquals(marker * base, marker * placement.scale + placement.offsetY, .01f)
                assertEquals(placement.scale, placement.canvasScale(bounds, plan.width, plan.height), .0001f)
                val fallback = checkNotNull(plan.fallback(800, height))
                val bitmapWidth = (800 * fallback.scale).toInt()
                val crop = checkNotNull(fallback.visibleCrop(bitmapWidth, (height * fallback.scale).toInt()))
                val scale = placement.canvasScale(bounds, crop.width, crop.height)
                assertTrue(bounds.width + 2 * kotlin.math.abs(placement.offsetX) <= crop.width * scale + .001f)
                assertTrue(bounds.height + 2 * kotlin.math.abs(placement.offsetY) <= crop.height * scale + .001f)
                assertTrue(bounds.width + 2 * kotlin.math.abs(placement.offsetX) <= plan.width * placement.scale + .001f)
                assertTrue(bounds.height + 2 * kotlin.math.abs(placement.offsetY) <= plan.height * placement.scale + .001f)
            }
            for (full in listOf(false, true)) {
                val wide = checkNotNull(map.capture(2736, 800, full))
                val fit = map.placement(wide, 2736, 800, full, full)
                assertEquals(1f, fit.zoom, 0f)
                assertEquals(0f, fit.offsetX, 0f)
            }
        }
    }

    @Test fun smallerPromptLeavesMoreMapVisibleAndRoomForBothTurnAndEta() {
        // The 612px inset must fit a three-digit distance, turn, six-character road and ETA.
        assertTrue(layout.bannerHeight in 74f..82f)
        assertTrue(layout.textSize in 34f..37f)
        assertTrue(15f * layout.textSize + 3 * layout.bannerHeight * .16f <= safe.width)
        val full = ClusterMapLayout(view, view)
        assertEquals(246.24f, full.bannerHeight, .01f)
        assertEquals(115.73f, full.textSize, .01f)
        val tiny = ClusterMapLayout(view, DisplayRect(0, 0, 64, 48))
        assertTrue(tiny.bannerHeight <= 48f)
        assertTrue(tiny.textSize >= 6f)
    }

    @Test fun insetBannerRemeasuresEtaAndUsesTheWholeRowWhenEtaIsHidden() {
        val measure = { text: String, size: Float -> if (text == "18:21") 2.6f * size else text.length * size }
        val label = "路".repeat(15)
        val fit = layout.fitBanner(label, "18:21", measure)
        assertTrue(fit.size < layout.textSize)
        assertTrue(measure(label, fit.size) <= fit.labelWidth)
        assertEquals(safe.right.toFloat(), fit.etaX + measure("18:21", fit.size) + fit.padding, .01f)
        assertEquals(fit.etaX, safe.x + fit.padding * 2 + fit.labelWidth, .01f)

        val noEta = layout.fitBanner(label, null, measure)
        assertEquals(layout.textSize, noEta.size, .01f)
        assertEquals(safe.width.toFloat(), noEta.labelWidth + 2 * noEta.padding, .01f)
        val long = layout.fitBanner("路".repeat(80), "18:21", measure)
        assertTrue(long.size in 29f..31f)
        assertTrue(long.labelWidth > 0 && long.labelWidth < long.etaX - safe.x)
        val ordinary = ClusterMapLayout(view, view)
        assertEquals(ordinary.textSize, ordinary.fitBanner(label, "18:21", measure).size, .01f)
    }

    @Test fun insetSafeAreaKeepsThePromptAndCompassClearOfTheRecenteredCar() {
        // Both full guidance and the map card put the vehicle in the lower part of the view.
        assertEquals(safe.y.toFloat(), layout.bannerTop, 0f)
        assertTrue(layout.bannerBottom < 667f - 40f)
        assertTrue(layout.compassY - layout.compassRadius > layout.bannerBottom)
        assertTrue(layout.compassY + layout.compassRadius < safe.bottom)
        for (y in listOf(667f, 687f)) assertTrue(y > layout.compassY + layout.compassRadius)
    }

    @Test fun ordinaryLayoutKeepsTheBottomBannerAndAllOverlaysStayInBounds() {
        val ordinary = ClusterMapLayout(view, view)
        assertEquals(view.bottom.toFloat(), ordinary.bannerBottom, 0.01f)
        for (area in listOf(view, safe, DisplayRect(100, 50, 64, 48), DisplayRect(30, 25, 1000, 48))) {
            val map = ClusterMapLayout(view, area)
            assertTrue(map.bannerTop >= area.y && map.bannerBottom <= area.bottom)
            val top = map.compassY - map.compassRadius
            val bottom = map.compassY + map.compassRadius
            assertTrue(top >= area.y && bottom <= area.bottom)
            assertTrue(top >= map.bannerBottom || bottom <= map.bannerTop)
        }
    }
}
