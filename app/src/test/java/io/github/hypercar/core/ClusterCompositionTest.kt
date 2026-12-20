package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class ClusterCompositionTest {
    @Test fun reusingTheBridgeDoesNotReuseAnotherEncodersOverlay() {
        val texture = ClusterOverlayCache()
        val first = Any()
        val second = Any()
        assertTrue(texture.needsUpload(first, 1))
        texture.uploaded(first, 1)
        assertFalse(texture.needsUpload(first, 1))
        assertTrue(texture.needsUpload(first, 2))
        assertTrue(texture.needsUpload(second, 1))
        texture.reset()
        assertTrue(texture.needsUpload(first, 1))
    }

    @Test fun onlyTheMapIsDimmedForNightInBothRenderers() {
        assertEquals(1f, clusterMapBrightness(false), 0f)
        assertEquals(0, clusterMapShade(false))
        assertEquals(.75f, clusterMapBrightness(true), .002f)
        assertEquals(64, clusterMapShade(true))
    }
}
