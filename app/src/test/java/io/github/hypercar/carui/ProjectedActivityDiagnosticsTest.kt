package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectedActivityDiagnosticsTest {
    @Test fun describesVisibleWindowAboveHomeOnOnlyTheProjectedDisplay() {
        val windows = """
            Window #0 Window{aaa u0 com.example.phone/.Home}:
              mDisplayId=0
              isVisible=true
            Window #1 Window{bbb u0 InputMethod}:
              mDisplayId=37
              isVisible=false
            Window #2 Window{ccc u0 KeyguardPresentation}:
              mDisplayId=37
              mOwnerUid=1000 showForAllUsers=true package=com.android.systemui appop=NONE
              mAttrs={(0,0)(fillxfill) ty=KEYGUARD_DIALOG}
              isVisible=true
            Window #3 Window{ddd u0 io.github.hypercar/.carui.CarHomeActivity}:
              mDisplayId=37
              isVisible=true
            Window #4 Window{eee u0 com.autonavi.minimap/.activity.UcarMapActivity}:
              mDisplayId=38
              mOwnerUid=1001 package=com.autonavi.minimap
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
        """.trimIndent()
        assertEquals("topWindow=KeyguardPresentation owner=com.android.systemui type=KEYGUARD_DIALOG",
            ProjectedActivityDiagnostics.describeWindow(windows, 37))
        assertEquals("topWindow=unknown", ProjectedActivityDiagnostics.describeWindow(windows, 3))
        assertEquals("topWindow=com.autonavi.minimap/.activity.UcarMapActivity owner=com.autonavi.minimap type=BASE_APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(windows, 38))
    }

    @Test fun identifiesOrdinaryWindowsWithoutExportingFreeFormTitles() {
        val window = """
            Window #0 Window{abc u0 Private message text}:
              mDisplayId=4
              mOwnerUid=1000 showForAllUsers=true package=com.example.app appop=NONE
              mAttrs={(0,0)(fillxfill) ty=APPLICATION}
              isVisible=true
        """.trimIndent()
        assertEquals("topWindow=unnamed owner=com.example.app type=APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(window, 4))
        assertEquals("topWindow=com.example.app/.Home owner=com.example.app type=APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(window.replace("Private message text", "com.example.app/.Home"), 4))
        assertEquals("topWindow=unknown", ProjectedActivityDiagnostics.describeWindow(window.substringBefore("isVisible="), 4))
    }

    @Test fun describesTopActivityAndItsVisibilityOnOnlyTheRequestedDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{aaaa visible=true}
                * Hist #0: ActivityRecord{aaaa u0 com.example.phone/.Home t1}
                  nowVisible=true mVisibleRequested=true
            Display #3420 (activities from top to bottom):
              * Task{bbbb visible=false}
                * Hist #1: ActivityRecord{bbbb u0 io.github.hypercar/.CarHome t2}
                  nowVisible=false mVisibleRequested=false
                * Hist #0: ActivityRecord{cccc u0 com.example.previous/.Page t2}
                  nowVisible=true mVisibleRequested=true
        """.trimIndent()
        assertEquals(
            "topActivity=io.github.hypercar/.CarHome nowVisible=false visibleRequested=false",
            ProjectedActivityDiagnostics.describe(dump, 3420),
        )
        assertEquals("topActivity=unknown visibility=unknown", ProjectedActivityDiagnostics.describe(dump, 12))
    }
}
