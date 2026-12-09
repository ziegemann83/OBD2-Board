package de.boraobd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

object Theme {
    val BG = Color.rgb(11, 12, 16)
    val CARD = Color.rgb(22, 24, 31)
    val BORDER = Color.rgb(35, 38, 47)
    val TEXT = Color.rgb(243, 244, 247)
    val MUTED = Color.rgb(139, 147, 163)
    val GREEN = Color.rgb(52, 211, 153)
    val AMBER = Color.rgb(251, 191, 36)
    val RED = Color.rgb(248, 113, 113)
    val ALARM_BG = Color.rgb(185, 28, 28)
    val OFF = Color.rgb(38, 42, 51)

    fun zone(per100: Double) = when {
        per100 < 6.5 -> GREEN
        per100 < 10.0 -> AMBER
        else -> RED
    }
}

/** 20 segments; lit segments take the zone color (l/100 km) or grey (l/h). */
class SegmentBar(context: Context) : View(context) {
    var value = 0.0
        set(v) { field = v; invalidate() }
    var max = 20.0
    var moving = true
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val n = 20
        val gap = 3f * resources.displayMetrics.density
        val w = (width - gap * (n - 1)) / n
        val r = 3f * resources.displayMetrics.density
        for (i in 0 until n) {
            val at = (i + 0.5) / n * max
            paint.color = when {
                value < at -> Theme.OFF
                moving -> Theme.zone(at)
                else -> Color.rgb(201, 205, 214)
            }
            val x = i * (w + gap)
            rect.set(x, 0f, x + w, height.toFloat())
            canvas.drawRoundRect(rect, r, r, paint)
        }
    }
}

/** Simple rounded fill bar 0..1 (fuel level). */
class FillBar(context: Context) : View(context) {
    var fraction = 0.0
        set(v) { field = v.coerceIn(0.0, 1.0); invalidate() }
    var color = Theme.TEXT
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.OFF }
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(rect, r, r, bg)
        if (fraction > 0) {
            fg.color = color
            rect.set(0f, 0f, maxOf(h, (width * fraction).toFloat()), h)
            canvas.drawRoundRect(rect, r, r, fg)
        }
    }
}

/** History of the consumption: one point per second, 5 minutes, NaN = standing. */
class GraphData(val capacity: Int = 300) {
    val values = DoubleArray(capacity) { Double.NaN }
    var head = 0
        private set

    fun push(v: Double) {
        values[head] = v
        head = (head + 1) % capacity
    }
}

/** Consumption curve in front of green / amber / red zone bands. */
class GraphView(context: Context, private val data: GraphData) : View(context) {
    private val max = 20.0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 232, 238)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
    }
    private val band = Paint()
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 11f * resources.displayMetrics.scaledDensity
        letterSpacing = 0.1f
    }
    private val path = Path()

    fun refresh() = invalidate()

    private fun y(v: Double) = (height - (v / max).coerceIn(0.0, 1.0) * height).toFloat()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        band.color = Color.argb(18, 52, 211, 153)
        canvas.drawRect(0f, y(6.5), w, height.toFloat(), band)
        band.color = Color.argb(18, 251, 191, 36)
        canvas.drawRect(0f, y(10.0), w, y(6.5), band)
        band.color = Color.argb(13, 248, 113, 113)
        canvas.drawRect(0f, 0f, w, y(10.0), band)
        canvas.drawText("LETZTE 5 MIN", w - label.measureText("LETZTE 5 MIN") - 8f, label.textSize + 4f, label)

        path.reset()
        var penDown = false
        val n = data.capacity
        for (i in 0 until n) {
            val v = data.values[(data.head + i) % n]
            if (v.isNaN()) {
                penDown = false
                continue
            }
            val x = i / (n - 1f) * w
            if (penDown) path.lineTo(x, y(v)) else path.moveTo(x, y(v))
            penDown = true
        }
        canvas.drawPath(path, line)
    }
}

/** Bar chart: one bar per month (average consumption), label below, value above. */
class BarChart(context: Context) : View(context) {
    var bars: List<Pair<String, Double?>> = emptyList()
        set(v) { field = v; invalidate() }
    private val d = resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 13f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.TEXT
        textSize = 14f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (bars.isEmpty()) return
        val max = maxOf(10.0, bars.mapNotNull { it.second }.maxOrNull() ?: 0.0)
        val slot = width.toFloat() / bars.size
        val bottom = height - text.textSize - 8 * d
        val top = value.textSize + 6 * d
        bars.forEachIndexed { i, (label, v) ->
            val cx = slot * i + slot / 2
            canvas.drawText(label, cx, height - 4 * d, text)
            if (v == null) {
                canvas.drawText("–", cx, bottom - 4 * d, text)
                return@forEachIndexed
            }
            val h = ((v / max) * (bottom - top)).toFloat()
            bar.color = Theme.zone(v)
            rect.set(cx - slot * 0.28f, bottom - h, cx + slot * 0.28f, bottom)
            canvas.drawRoundRect(rect, 6 * d, 6 * d, bar)
            canvas.drawText(String.format(java.util.Locale.GERMANY, "%.1f", v), cx, bottom - h - 6 * d, value)
        }
    }
}
