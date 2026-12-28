package io.github.hypercar.core

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterMapPerformanceTest {
    @Test fun carPlusSeparatesNativeMissesFromFallbackWithoutMislabelingCarWith() {
        val perf = ClusterMapPerformance()
        perf.begin(0)
        perf.amapSnapshot(false, 120_000_000L, false, carPlus = true)
        perf.amapSnapshot(true, 238_000_000L, true, carPlus = true)
        val line = requireNotNull(perf.finish(15_000, true))
        assertTrue("carplus_amap_native_us=120000" in line && "xiaomi" !in line)
        assertTrue("snapshot_misses=1 snapshot_ge200ms=1" in line)
    }

    @Test fun xiaomiAmapSeparatesCropAndRetryCostAndResetsAfterReporting() {
        val perf = ClusterMapPerformance()
        perf.begin(0)
        perf.amapSnapshot(false, 200_000_000L, false)
        perf.amapSnapshot(true, 199_999_000L, true)
        val line = checkNotNull(perf.finish(15_000, true))
        assertTrue(line.contains("xiaomi_amap_native_us=200000/200000/200000(n=1)"))
        assertTrue(line.contains("fallback_us=199999/199999/199999(n=1)"))
        assertTrue(line.contains("snapshot_misses=1 snapshot_ge200ms=1"))
        perf.begin(15_000)
        assertTrue("xiaomi_amap" !in checkNotNull(perf.finish(30_000, true)))
    }

    @Test fun sourceAndGpuFallbackAreNotAttributedToTheLastCardInTheWindow() {
        val perf = ClusterMapPerformance()
        perf.begin(0)
        perf.source(8, 1)
        perf.capture(50_000, viaGpu = true)
        perf.source(8, 2)
        perf.source(9, 2)
        perf.capture(150_000)
        val mixed = checkNotNull(perf.finish(15_000, true))
        assertTrue(mixed, mixed.contains("source=mixed mode=mixed") && !mixed.contains("card="))
        perf.begin(15_000)
        perf.source(9, 2)
        perf.capture(200_000, viaGpu = true)
        val stable = checkNotNull(perf.finish(30_000, true))
        assertTrue(stable, stable.contains("card=9 scene=2 mode=gpu_zero_copy"))
    }

    @Test fun recordsOnlyAttemptedStagesAndReportsOncePerWindow() {
        val perf = ClusterMapPerformance()
        for (i in 1..50) {
            perf.begin((i - 1) * 300L)
            perf.capture(i * 1_000_000L)
            val produced = i % 10 != 0
            if (produced) {
                perf.compose(345_000L)
                perf.codec(7_000_000L)
            }
            if (i == 1 || i == 49) perf.uploaded(4_096L)
            val report = perf.finish(i * 300L, produced)
            if (i < 50) {
                assertNull(report)
                continue
            }
            val text = checkNotNull(report)
            assertTrue(text, text.contains("frames=45 dropped=5 fps=3.0"))
            assertTrue(text, text.contains("capture_us=25500/48000/50000(n=50)"))
            assertTrue(text, text.contains("compose_us=345/345/345(n=45)"))
            assertTrue(text, text.contains("codec_wait_us=7000/7000/7000(n=45)"))
            assertTrue(text, text.contains("overlay_bytes=8192"))
        }
        perf.begin(15_000)
        perf.codec(1_000_000)
        val next = checkNotNull(perf.finish(30_000, true))
        assertTrue(next, next.contains("frames=1 dropped=0 fps=0.1"))
        assertTrue(next, next.contains("capture_us=-"))
        assertTrue(next, next.contains("codec_wait_us=1000/1000/1000(n=1)"))
        assertTrue(next, next.contains("overlay_bytes=0"))
    }

    @Test fun parkedProbeAndStaticMapWaitDoNotInflateCodecLatency() {
        val perf = ClusterMapPerformance()
        perf.begin(0)
        perf.codec(2_000_000)
        assertNull(perf.finish(500, true))
        for (i in 1..29) {
            val start = 60_500L + (i - 1) * 500
            perf.begin(start)
            perf.mapWait(450_000_000)
            perf.codec(2_000_000)
            val report = perf.finish(start + 500, true)
            if (i < 29) assertNull(report) else {
                val text = checkNotNull(report)
                assertTrue(text, text.contains("frames=30 dropped=0 fps=2.0"))
                assertTrue(text, text.contains("map_wait_us=450000/450000/450000(n=29)"))
                assertTrue(text, text.contains("codec_wait_us=2000/2000/2000(n=30)"))
            }
        }
    }
}
