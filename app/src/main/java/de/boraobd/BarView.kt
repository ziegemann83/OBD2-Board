package de.boraobd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Horizontal bar 0..max with tick marks; color is set from outside. */
class BarView(context: Context) : View(context) {
    var max = 20.0
    var value = 0.0
        set(v) {
            field = v
            invalidate()
        }
    var barColor = Color.GREEN
        set(c) {
            field = c
            invalidate()
        }

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 40, 46) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(110, 110, 120)
        strokeWidth = 3f
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, bg)
        val frac = (value / max).coerceIn(0.0, 1.0).toFloat()
        if (frac > 0) {
            fill.color = barColor
            rect.set(0f, 0f, maxOf(h, w * frac), h)
            canvas.drawRoundRect(rect, r, r, fill)
        }
        var t = 5.0
        while (t < max) {
            val x = (t / max * w).toFloat()
            canvas.drawLine(x, h * 0.2f, x, h * 0.8f, tick)
            t += 5.0
        }
    }
}
