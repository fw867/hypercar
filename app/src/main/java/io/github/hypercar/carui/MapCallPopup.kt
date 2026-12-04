package io.github.hypercar.carui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import io.github.hypercar.R

internal data class MapCallPopup(val call: CarCallPopup, val bounds: DisplayRect) {
    private val width = bounds.width.toFloat()
    private val height = bounds.height.toFloat()
    private val padding = width * .06f
    private val buttonTop = height * .60f
    private val buttonWidth = (width - (call.actions.size + 1) * padding) / call.actions.size.coerceAtLeast(1)

    fun contains(x: Int, y: Int) = x in bounds.x until bounds.right && y in bounds.y until bounds.bottom

    fun actionAt(x: Int, y: Int): CarCallAction? {
        if (y - bounds.y < buttonTop || y - bounds.y >= height * .90f) return null
        return call.actions.firstOrNull { action ->
            val left = buttonLeft(action)
            x - bounds.x >= left && x - bounds.x < left + buttonWidth
        }
    }

    fun draw(context: android.content.Context, canvas: Canvas, focused: CarCallAction?) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        val radius = height * .09f
        paint.color = 0xFF171B24.toInt()
        canvas.drawRoundRect(0f, 0f, width, height, radius, radius, paint)
        paint.textSize = height * .14f
        paint.color = 0xFFD6DFEF.toInt()
        canvas.drawText(context.getString(call.titleRes), padding, height * .25f, paint)
        paint.textSize = height * .20f
        paint.color = android.graphics.Color.WHITE
        val caller = TextUtils.ellipsize(call.number ?: context.getString(R.string.car_number_hidden), paint, width - 2 * padding, TextUtils.TruncateAt.END)
        canvas.drawText(caller.toString(), padding, height * .49f, paint)
        for (action in call.actions) {
            val left = buttonLeft(action)
            val bottom = height * .90f
            paint.color = action.color.toInt()
            canvas.drawRoundRect(left, buttonTop, left + buttonWidth, bottom, radius, radius, paint)
            paint.color = android.graphics.Color.WHITE
            if (action == focused) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                canvas.drawRoundRect(left, buttonTop, left + buttonWidth, bottom, radius, radius, paint)
                paint.style = Paint.Style.FILL
            }
            paint.textSize = height * .14f
            val baseline = (buttonTop + bottom - paint.ascent() - paint.descent()) / 2
            val label = context.getString(action.labelRes)
            canvas.drawText(label, left + (buttonWidth - paint.measureText(label)) / 2, baseline, paint)
        }
    }

    private fun buttonLeft(action: CarCallAction) = padding + call.actions.indexOf(action) * (padding + buttonWidth)

    companion object {
        fun layout(call: CarCallPopup, safe: DisplayRect): MapCallPopup {
            val height = (safe.height * .25f).toInt().coerceAtLeast(1)
            val width = minOf(safe.width, height * 2 + height / 3)
            return MapCallPopup(call, DisplayRect(safe.x + (safe.width - width) / 2,
                safe.y + safe.height / 32, width, height))
        }
    }
}
