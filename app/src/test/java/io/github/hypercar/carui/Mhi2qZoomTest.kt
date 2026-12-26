package io.github.hypercar.carui

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class Mhi2qZoomTest {
    @Test fun matchesLukaDirectionAndAndroidPointerOrder() {
        for ((w,h) in listOf(1024 to 480, 456 to 450, 160 to 120)) {
            for (dir in 0..1) {
                val f = Mhi2qZoom.frames(w,h,dir)
                assertEquals(listOf(0,5,2,2,2,2,2,6,1), f.map { it.masked })
                assertEquals(listOf(1,2,2,2,2,2,2,2,1), f.map { it.pointerCount })
                assertEquals(261, f[1].action)
                assertEquals(262, f[7].action)
                assertTrue(f.all { it.x in 0 until w && it.y == h/2 })
                assertEquals(dir == 0, f.first().x > f.last().x)
                assertEquals(h/2, f.first().y)
                assertEquals(MotionEvent.ACTION_CANCEL, f[3].cancelAfter()!!.masked)
                assertEquals(1, f[7].cancelAfter()!!.pointerCount)
                assertNull(f.last().cancelAfter())
            }
        }
    }

    @Test fun reusedDisplayIdCannotReviveAnOldWheelEvent() {
        fun card() = InstrumentMapSource.Binding(9, 800, 480, MapPresentation.CARD)
        val binding = card()
        val request = Any()
        val page = CarTouchPage()
        val zoom = WheelZoom(binding, page.snapshot(), request, 0, 100, 17, 1)
        assertTrue(zoom.matches(17, binding, request))
        assertFalse(zoom.matches(18, binding, request))
        assertFalse(zoom.matches(17, card(), request))
        assertFalse(zoom.matches(17, binding, null))
        assertFalse(zoom.matches(17, binding, Any()))
        page.showMap(true)
        assertFalse(WheelZoom(binding, page.snapshot(), request, 0, 100, 17, 1).matches(17, binding, request))
        val main = InstrumentMapSource.Binding(0, 800, 480, MapPresentation.CARD)
        page.showMap(false)
        assertFalse(WheelZoom(main, page.snapshot(), request, 0, 100, 17, 1).matches(17, main, request))
        val baidu = InstrumentMapSource.Binding(9, 800, 480, MapPresentation.CARD, MapProvider.BAIDU,
            BaiduMapAccess { true }.also { it.confirm() })
        assertFalse(WheelZoom(baidu, page.snapshot(), request, 0, 100, 17, 1).matches(17, baidu, request))
    }

    @Test fun rejectsUnsupportedDirectionOrInvalidSurface() {
        assertTrue(Mhi2qZoom.frames(1024,480,-1).isEmpty())
        assertTrue(Mhi2qZoom.frames(1024,480,2).isEmpty())
        assertTrue(Mhi2qZoom.frames(0,480,0).isEmpty())
        assertTrue(Mhi2qZoom.frames(240,90,0).isEmpty())
    }
}
