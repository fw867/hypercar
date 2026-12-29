package io.github.hypercar.carui

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Handler
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Read the composed encoder input before video compression. Called on Dispatchers.IO. */
internal suspend fun saveCarFrame(resolver: ContentResolver, surface: Surface, width: Int, height: Int,
                                  handler: Handler, current: () -> Boolean): Boolean {
    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val result = CompletableDeferred<Int>()
    try {
        PixelCopy.request(surface, image, { result.complete(it) }, handler)
    } catch (e: RuntimeException) {
        image.recycle()
        throw e
    }
    try {
        if (withTimeoutOrNull(1500) { result.await() } != PixelCopy.SUCCESS || !current()) return false
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "HyperCar-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HyperCar")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        var published = false
        try {
            val written = resolver.openOutputStream(uri)?.use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (written != true) return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            published = resolver.update(uri, values, null, null) == 1
            return published
        } finally {
            if (!published) resolver.delete(uri, null, null)
        }
    } finally {
        // Even on timeout or cancellation the GPU may still own the destination.
        result.invokeOnCompletion { image.recycle() }
    }
}
