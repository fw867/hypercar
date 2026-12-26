package io.github.hypercar.carui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas

internal fun gtSpeedSweep(kmh: Int) = kmh.coerceIn(0, 240) * (270f / 240f)

/** Same instrument artwork in the store and the car. All dimensions use a 200-unit square. */
internal class GtDial(night: Boolean) {
    private val white = if (night) 0xFFE5F6FF.toInt() else Color.WHITE
    private val cyan = if (night) 0xFF65E6FF.toInt() else 0xFF8AF8FF.toInt()
    private val coral = 0xFFFF7359.toInt()
    private val muted = 0xFF7398AC.toInt()
    private val ink = 0xFF061121.toInt()
    private val rim = SweepGradient(0f, 0f,
        intArrayOf(muted, ink, cyan, muted, ink, white, muted, cyan, ink, muted), null)
    private val face = RadialGradient(-22f, -50f, 142f,
        if (night) intArrayOf(0xFF143B53.toInt(), ink, 0xFF061726.toInt())
        else intArrayOf(0xFF245875.toInt(), 0xFF08172D.toInt(), 0xFF103446.toInt()),
        floatArrayOf(0f, .63f, 1f), Shader.TileMode.CLAMP)
    private val scaleLight = LinearGradient(-80f, 0f, 80f, 0f,
        intArrayOf(0xFF3C9CFF.toInt(), cyan, 0xFF66FFE8.toInt(), coral),
        floatArrayOf(0f, .48f, .76f, 1f), Shader.TileMode.CLAMP)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lettering = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val pointer = Path().apply {
        moveTo(0f, -96f)
        lineTo(12f, -73f)
        lineTo(0f, -78f)
        lineTo(-12f, -73f)
        close()
    }
    private val facet = Path().apply {
        moveTo(0f, -53f)
        lineTo(11f, -20f)
        lineTo(0f, 0f)
        close()
    }
    private val cardinal = arrayOf("N", "E", "S", "W")

    fun draw(scope: DrawScope, w: Float, h: Float, slot: DesktopSlot, value: Int?, font: Int) {
        val canvas = scope.drawContext.canvas.nativeCanvas
        val save = canvas.save()
        try {
            canvas.translate(w / 2, h / 2)
            val factor = minOf(w, h) / 200f
            canvas.scale(factor, factor)
            canvas.drawCircle(0f, 3f, 97f, solid(0x42031020))
            canvas.drawCircle(0f, 0f, 96f, solid(ink))
            canvas.drawCircle(0f, 0f, 92f, line(white, 7f, rim))
            fill.shader = face
            canvas.drawCircle(0f, 0f, 88f, fill)
            canvas.drawCircle(0f, 0f, 86f, line(0x805ADFFF.toInt(), 1.5f))
            val fontScale = (font / 100f).coerceAtMost(1.15f)
            if (slot == DesktopSlot.SPEED) canvas.speed(value, fontScale)
            else canvas.compass(value, fontScale)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun solid(rgb: Int) = fill.apply { shader = null; color = rgb }
    private fun line(rgb: Int, width: Float, gradient: Shader? = null) = stroke.apply {
        shader = gradient
        color = rgb
        strokeWidth = width
    }

    private fun Canvas.label(text: String, x: Float, y: Float, size: Float, rgb: Int) {
        lettering.color = rgb
        lettering.textSize = size
        drawText(text, x, y, lettering)
    }

    private fun Canvas.speed(value: Int?, fontScale: Float) {
        drawArc(-78f, -78f, 78f, 78f, 135f, 270f, false, line(0xFF29475E.toInt(), 9f))
        drawArc(-84f, -84f, 84f, 84f, 135f, 270f, false, line(white, 2.5f, scaleLight))
        if (value != null && value > 0) {
            val sweep = gtSpeedSweep(value)
            drawArc(-78f, -78f, 78f, 78f, 135f, sweep, false, line(0x485CE7FF, 16f))
            drawArc(-78f, -78f, 78f, 78f, 135f, sweep, false, line(white, 9f, scaleLight))
        }
        val mark = save()
        rotate(-135f)
        for (i in 0..24) {
            val major = i % 4 == 0
            val tint = when {
                i >= 21 -> coral
                major -> white
                else -> cyan
            }
            drawLine(0f, -72f, 0f, if (major) -58f else -65f, line(tint, if (major) 4f else 2f))
            rotate(11.25f)
        }
        restoreToCount(mark)
        label(value?.toString() ?: "—", 0f, 18f, (if ((value ?: 0) >= 100) 54f else 64f) * fontScale, white)
        label("km/h", 0f, 52f, 24f, cyan)
        for (i in -1..1) drawLine(i * 13f - 4f, 72f, i * 13f + 2f, 62f,
            line(if (i == 1) coral else cyan, 6f))
    }

    private fun Canvas.compass(value: Int?, fontScale: Float) {
        val mark = save()
        for (i in 0 until 48) {
            val major = i % 3 == 0
            drawLine(0f, -83f, 0f, if (major) -74f else -79f,
                line(if (major) cyan else muted, if (major) 3.5f else 2f))
            rotate(7.5f)
        }
        restoreToCount(mark)
        drawCircle(0f, 0f, 49f, line(0x884E8CA6.toInt(), 2f))
        for (i in 0..3) {
            val sign = if (i < 2) 1 else -1
            label(cardinal[i], if (i % 2 == 0) 0f else 61f * sign,
                8f - (if (i % 2 == 0) 61f * sign else 0f), 23f, if (i == 0) coral else white)
        }
        val star = save()
        rotate(45f)
        repeat(4) {
            drawPath(facet, solid(0xFF3185A4.toInt()))
            scale(-1f, 1f)
            drawPath(facet, solid(cyan))
            scale(-1f, 1f)
            rotate(90f)
        }
        restoreToCount(star)
        drawCircle(0f, 0f, 35f, solid(ink))
        drawCircle(0f, 0f, 35f, line(muted, 2f))
        label(value?.let { "$it°" } ?: "—", 0f, 10f, 28f * fontScale, white)
        if (value != null) {
            rotate(value.toFloat())
            drawArc(-80f, -80f, 80f, 80f, -108f, 36f, false, line(0x77FF673D, 11f))
            drawPath(pointer, solid(coral))
            drawPath(pointer, line(white, 1.6f))
        }
    }
}
