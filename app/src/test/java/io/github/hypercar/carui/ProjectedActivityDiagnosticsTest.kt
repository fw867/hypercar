package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectedActivityDiagnosticsTest {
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
