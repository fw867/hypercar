package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.TextPaint
import android.text.TextUtils
import io.github.hypercar.carui.DisplayRect

internal class ClusterOverlay(val bitmap: Bitmap, val bounds: DisplayRect, val revision: Long) {
    fun drawOn(canvas: Canvas) = canvas.drawBitmap(bitmap, bounds.x.toFloat(), bounds.y.toFloat(), null)
}

/** Owned by the serial type-111 sampler. GL uploads finish before the next update. */
internal class ClusterGuidance : AutoCloseable {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val arrow = Path()
    private var previous: ClusterGuidanceKey? = null
    var revision = 0L
        private set
    var banner: ClusterOverlay? = null
        private set
    var compass: ClusterOverlay? = null
        private set

    private inline fun render(old: ClusterOverlay?, bounds: DisplayRect, draw: (Canvas) -> Unit): ClusterOverlay {
        val bitmap = old?.bitmap?.takeIf { it.width == bounds.width && it.height == bounds.height }
            ?: run {
                old?.bitmap?.recycle()
                Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888).apply {
                    density = Bitmap.DENSITY_NONE
                }
            }
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        canvas.translate(-bounds.x.toFloat(), -bounds.y.toFloat())
        draw(canvas)
        return ClusterOverlay(bitmap, bounds, revision)
    }

    fun update(incoming: ClusterGuidanceKey?) {
        val key = incoming?.takeIf { it.layout.showGuidanceOverlay }
        val old = previous
        if (key == old) return
        revision++
        if (key == null) {
            close()
            return
        }
        val layout = key.layout
        val panel = if (key.night == false) 0xEAF4F7F9.toInt() else 0xEA10232B.toInt()
        val label = if (key.night == false) 0xFF13242C.toInt() else Color.WHITE
        if (key.bannerChanged(old)) {
            banner = render(banner, checkNotNull(layout.bannerBounds())) { canvas ->
                val safe = layout.safe
                paint.color = panel
                canvas.drawRect(safe.x.toFloat(), layout.bannerTop, safe.right.toFloat(), layout.bannerBottom, paint)
                paint.color = label
                val fit = layout.fitBanner(key.text, key.eta) { text, size ->
                    paint.textSize = size
                    paint.measureText(text)
                }
                paint.textSize = fit.size
                val baseline = layout.bannerTop + layout.bannerHeight * 0.5f - (paint.ascent() + paint.descent()) / 2
                val text = TextUtils.ellipsize(key.text, paint, fit.labelWidth, TextUtils.TruncateAt.END)
                canvas.drawText(text.toString(), safe.x + fit.padding, baseline, paint)
                key.eta?.let { canvas.drawText(it, fit.etaX, baseline, paint) }
            }
        }
        if (key.course == null) {
            compass?.bitmap?.recycle()
            compass = null
        } else if (key.compassChanged(old)) {
            compass = render(compass, checkNotNull(layout.compassBounds())) { canvas ->
                val radius = layout.compassRadius
                val x = layout.safe.right - radius * 1.25f
                val y = layout.compassY
                paint.color = panel
                canvas.drawCircle(x, y, radius, paint)
                paint.color = label
                canvas.rotate(key.course.toFloat(), x, y)
                arrow.reset()
                arrow.moveTo(x, y - radius * 0.63f)
                arrow.lineTo(x + radius * 0.38f, y + radius * 0.39f)
                arrow.lineTo(x, y + radius * 0.18f)
                arrow.lineTo(x - radius * 0.38f, y + radius * 0.39f)
                arrow.close()
                canvas.drawPath(arrow, paint)
            }
        }
        previous = key
    }

    override fun close() {
        banner?.bitmap?.recycle()
        compass?.bitmap?.recycle()
        banner = null
        compass = null
        previous = null
    }
}
