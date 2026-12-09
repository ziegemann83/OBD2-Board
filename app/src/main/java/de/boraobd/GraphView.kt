package de.boraobd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Consumption over the last 5 minutes (one point per second, gaps when standing still). */
class GraphView(context: Context) : View(context) {
    private val capacity = 300
    private val values = DoubleArray(capacity) { Double.NaN }
    private var head = 0
    var max = 20.0

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(76, 217, 100)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(55, 55, 62)
        strokeWidth = 2f
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 120, 130)
        textSize = 26f
    }
    private val path = Path()

    fun push(v: Double) {
        values[head] = v
        head = (head + 1) % capacity
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        var t = 5.0
        while (t < max) {
            val y = (h - t / max * h).toFloat()
            canvas.drawLine(0f, y, w, y, grid)
            canvas.drawText(t.toInt().toString(), 4f, y - 4f, label)
            t += 5.0
        }
        canvas.drawText("letzte 5 min", w - 150f, h - 6f, label)
        path.reset()
        var penDown = false
        for (i in 0 until capacity) {
            val v = values[(head + i) % capacity]
            if (v.isNaN()) {
                penDown = false
                continue
            }
            val x = i / (capacity - 1f) * w
            val y = (h - (v / max).coerceIn(0.0, 1.0) * h).toFloat()
            if (penDown) path.lineTo(x, y) else path.moveTo(x, y)
            penDown = true
        }
        canvas.drawPath(path, line)
    }
}
