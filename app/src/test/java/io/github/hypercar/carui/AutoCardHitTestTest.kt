package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class AutoCardHitTestTest {
    private class Card(val dpi: Int, val bg: Int = 0xdee4ea, val panel: Int = 0xffffff) {
        private val hit = AutoCardHitTest(1304 * dpi / 160, 468 * dpi / 160, dpi)
        val frame = IntArray(hit.columns * hit.rows) { bg }

        fun fill(left: Int, top: Int, right: Int, bottom: Int, color: Int = panel) {
            for (y in 0 until hit.rows) for (x in 0 until hit.columns) {
                if (x * 1304 / hit.columns in left until right && y * 468 / hit.rows in top until bottom)
                    frame[y * hit.columns + x] = color
            }
        }

        fun control(x: Int, y: Int) = hit.isControl(x / 1304f, y / 468f, frame)
    }

    @Test fun moreThanOneDensityAndTheme() {
        for (card in listOf(Card(160), Card(240), Card(320, 0x111723, 0x303642))) with(card) {
            fill(18, 18, 316, 126)
            fill(18, 138, 316, 254)
            fill(18, 266, 316, 450)
            fill(120, 280, 285, 332, 0x666666)
            fill(988, 18, 1286, 80)
            fill(1224, 174, 1286, 236)
            fill(1224, 250, 1286, 312)
            fill(1224, 324, 1286, 450)
            for ((x, y) in listOf(130 to 50, 296 to 160, 250 to 210, 92 to 320, 240 to 380,
                1020 to 57, 1250 to 204, 1250 to 288, 1250 to 350, 1250 to 422)) {
                assertTrue("dpi=$dpi control=($x,$y)", control(x, y))
            }
            for ((x, y) in listOf(500 to 55, 690 to 210, 1000 to 170, 1250 to 140, 380 to 379))
                assertFalse("dpi=$dpi map=($x,$y)", control(x, y))
        }
    }

    @Test fun collapseAndRecenterUseTheCurrentFrame() = with(Card(240)) {
        fill(18, 18, 316, 126)
        assertFalse(control(110, 338))
        assertFalse(control(650, 430))
        fill(588, 394, 716, 450)
        assertTrue(control(650, 430))
        assertFalse(control(650, 260))
    }

    @Test fun recenterOverPaleRoadDoesNotNeedAShadow() = with(Card(240, bg = 0xf6f8fc)) {
        fill(588, 394, 716, 450)
        fill(615, 415, 625, 426, 0x237be9)
        fill(650, 413, 660, 432, 0x111111)
        assertTrue(control(652, 421))
        fill(588, 394, 716, 450, bg)
        fill(580, 412, 724, 420, 0x777777)
        assertFalse(control(652, 421))
    }

    @Test fun searchSheetOwnsMiddleAndBackButton() = with(Card(240, bg = 0x676767)) {
        fill(18, 18, 1260, 450)
        fill(84, 28, 1230, 78, 0xe2e4ea)
        assertTrue(control(60, 50))
        assertTrue(control(640, 150))
        assertTrue(control(800, 310))
    }

    @Test fun nightSearchSheetHasLittleContrastWithDimmedMap() = with(Card(240, 0x0d1117, 0x202127)) {
        fill(18, 18, 1286, 450)
        assertTrue(control(612, 205))
    }

    @Test fun guidanceAndOverviewOnlyOwnVisibleControls() {
        for (card in listOf(Card(240), Card(240, 0x202837, 0x252629))) with(card) {
            fill(18, 18, 304, 192, 0x080b10)
            fill(30, 62, 85, 76, 0xffffff)
            fill(18, 192, 304, 236)
            fill(744, 18, 788, 80, 0x176bdf)
            fill(760, 34, 770, 68, 0xffffff)
            fill(1268, 110, 1280, 360, 0x12a34c)
            for ((x, y) in listOf(150 to 132, 350 to 54, 770 to 48, 1272 to 140, 1250 to 417))
                assertTrue("guidance ($x,$y)", control(x, y))
            for ((x, y) in listOf(1030 to 40, 1240 to 340, 150 to 352, 652 to 206))
                assertFalse("map ($x,$y)", control(x, y))

            fill(174, 18, 304, 236, bg)
            fill(18, 166, 174, 236, bg)
            assertFalse(control(285, 120))
            assertFalse(control(120, 202))
            assertTrue(control(208, 46))
        }
    }

    @Test fun movingTheMapDuringGuidanceExposesTemporaryButtons() = with(Card(240)) {
        fill(18, 18, 304, 192, 0x080b10)
        fill(30, 62, 85, 76, 0xffffff)
        fill(696, 388, 836, 450, 0x1669ee)
        fill(735, 413, 800, 422, 0xffffff)
        assertTrue(control(762, 416))
        assertTrue(control(122, 420))
        assertTrue(control(1250, 278))
        assertTrue(control(1040, 46))
        assertFalse(control(504, 410))
        fill(696, 388, 836, 450, bg)
        assertFalse(control(762, 416))
        assertFalse(control(122, 420))
        assertFalse(control(1250, 278))
    }

    @Test fun collapsedButtonsLeaveNoDeadZonesOverARoad() = with(Card(240)) {
        fill(18, 285, 44, 456, 0xfefefe)
        fill(1262, 168, 1286, 456, 0xffffff)
        assertFalse(control(211, 346))
        assertFalse(control(1240, 418))
        assertFalse(control(120, 61))
        assertFalse(control(1120, 42))
    }

    @Test fun insetSearchFieldsAndShortcutsStillBelongToThePanelInBothThemes() {
        for (night in listOf(false, true)) {
            val card = if (night) Card(240, 0x202738, 0x212126) else Card(240)
            with(card) {
                val field = if (night) 0x303036 else 0xeeeeee
                val text = if (night) 0xffffff else 0x222222
                fill(18, 18, 316, 126)
                fill(30, 25, 305, 76, field)
                fill(36, 34, 66, 66, 0x1669ee)
                fill(88, 42, 152, 55, text)
                fill(18, 262, 316, 440)
                fill(33, 278, 301, 342, field)
                fill(76, 300, 138, 312, text)
                fill(1224, 324, 1286, 450)
                fill(1243, 352, 1270, 357, text)
                fill(1243, 417, 1270, 422, text)
                for ((x, y) in listOf(102 to 50, 96 to 310, 1253 to 356, 1254 to 421))
                    assertTrue("night=$night ($x,$y)", control(x, y))
            }
        }
    }

    @Test fun paleMapAndColoredRoadUnderCollapsedRecommendationsRemainClickable() = with(Card(240, 0xeff3f8)) {
        fill(246, 210, 262, 456, 0x52b4be)
        fill(105, 342, 148, 357, 0x6e7074)
        assertFalse(control(122, 350))
        assertFalse(control(232, 421))
    }

    @Test fun pressedZoomAndNarrowSearchRimAreStillControls() = with(Card(240, 0xeff3f8)) {
        fill(18, 18, 316, 126)
        fill(24, 25, 310, 76, 0xeff1f3)
        fill(28, 32, 65, 70, 0x177be4)
        fill(1224, 324, 1286, 386, 0xf3f3f3)
        fill(1243, 352, 1270, 357, 0x222222)
        fill(1254, 342, 1258, 369, 0x222222)
        assertTrue(control(116, 51))
        assertTrue(control(1255, 355))
    }

    @Test fun touchBindingDoesNotKeepAutoPolicyOnPhoneFallback() {
        val state = MapCardInputState()
        val texture = Any()
        state.bind(texture, 18, 1956, 701, 240)
        val old = state.acquire(texture)!!
        assertNotNull(old.autoControls)
        state.bind(texture, 18, 1956, 701)
        assertFalse(state.accepts(old))
        assertNull(state.acquire(texture)!!.autoControls)
    }
}
