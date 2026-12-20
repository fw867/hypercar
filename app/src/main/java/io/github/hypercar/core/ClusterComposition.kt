package io.github.hypercar.core

import java.lang.ref.WeakReference

// Versions start over with each encoder. The GPU bridge can outlive its owner.
internal class ClusterOverlayCache {
    private var source: WeakReference<Any>? = null
    private var version = -1L

    fun needsUpload(bitmap: Any, revision: Long) = version != revision || source?.get() !== bitmap

    fun uploaded(bitmap: Any, revision: Long) {
        if (source?.get() !== bitmap) source = WeakReference(bitmap)
        version = revision
    }

    fun reset() {
        source = null
        version = -1L
    }
}

internal fun clusterMapShade(night: Boolean) = if (night) 64 else 0
internal fun clusterMapBrightness(night: Boolean) = 1f - clusterMapShade(night) / 255f
