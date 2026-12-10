package de.boraobd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.floor

/** Curve of one [Channel] of a recording, time on the x axis. Touch shows the value. */
class LineChart(context: Context) : View(context) {
    var rows: List<RecRow> = emptyList()
        set(v) {
            field = v
            invalidate()
        }
    var channel: Channel = Channel.CONSUMPTION
        set(v) {
            field = v
            invalidate()
        }
    /** Selected index (touch), shared with the map. */
    var cursor: Int? = null
        set(v) {
            field = v
            invalidate()
        }
    var onCursor: ((Int?) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint().apply {
        color = Theme.BORDER
        strokeWidth = 1f * d
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 12f * d
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 1.5f * d
        textSize = 14f * d
    }

    private fun bounds(): Pair<Double, Double>? {
        val v = rows.mapNotNull { channel.get(it) }
        if (v.isEmpty()) return null
        var lo = v.min()
        var hi = v.max()
        if (channel == Channel.CONSUMPTION || channel == Channel.SPEED || channel == Channel.RPM || channel == Channel.GEAR) lo = 0.0
        if (hi - lo < 1e-6) hi = lo + 1
        return lo to hi
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (rows.size < 2) return false
        when (e.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val left = 44 * d
                val frac = ((e.x - left) / (width - left - 8 * d)).coerceIn(0f, 1f)
                val t = rows.first().tMs + (rows.last().tMs - rows.first().tMs) * frac
                val i = rows.indices.minByOrNull { kotlin.math.abs(rows[it].tMs - t) }
                cursor = i
                onCursor?.invoke(i)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val left = 44 * d
        val right = width - 8 * d
        val top = 8 * d
        val bottom = height - 22 * d
        val b = bounds()
        if (rows.size < 2 || b == null) {
            canvas.drawText("Keine Daten für ${channel.label}", left, height / 2f, label)
            return
        }
        val (lo, hi) = b
        val t0 = rows.first().tMs
        val t1 = rows.last().tMs.coerceAtLeast(t0 + 1)
        fun x(t: Long) = left + (right - left) * ((t - t0).toFloat() / (t1 - t0))
        fun y(v: Double) = (bottom - (bottom - top) * ((v - lo) / (hi - lo))).toFloat()

        for (i in 0..4) {
            val v = lo + (hi - lo) * i / 4
            val yy = y(v)
            canvas.drawLine(left, yy, right, yy, grid)
            canvas.drawText(fmtAxis(v), 4 * d, yy + 4 * d, label)
        }
        val minutes = (t1 - t0) / 60000.0
        val step = when {
            minutes <= 10 -> 1
            minutes <= 30 -> 5
            minutes <= 90 -> 10
            else -> 30
        }
        var m = 0
        while (m <= minutes) {
            val xx = x(t0 + m * 60000L)
            canvas.drawText("$m min", xx - 10 * d, height - 4 * d, label)
            m += step
        }

        // segments, coloured by consumption zone for the consumption channel
        var prev: Pair<Float, Float>? = null
        for (r in rows) {
            val v = channel.get(r)
            if (v == null) {
                prev = null
                continue
            }
            val p = x(r.tMs) to y(v)
            prev?.let {
                line.color = if (channel == Channel.CONSUMPTION) Theme.smooth(v) else Theme.GREEN
                canvas.drawLine(it.first, it.second, p.first, p.second, line)
            }
            prev = p
        }

        cursor?.takeIf { it in rows.indices }?.let { i ->
            val r = rows[i]
            val xx = x(r.tMs)
            canvas.drawLine(xx, top, xx, bottom, cursorPaint)
            val v = channel.get(r)
            val text = (v?.let { fmtAxis(it) } ?: "–") + " " + channel.unit +
                String.format(Locale.GERMANY, "  ·  %.1f min", (r.tMs - t0) / 60000.0)
            val tx = if (xx > width / 2) xx - cursorPaint.measureText(text) - 8 * d else xx + 8 * d
            canvas.drawText(text, tx, top + 14 * d, cursorPaint)
        }
    }

    private fun fmtAxis(v: Double) =
        if (kotlin.math.abs(v) >= 100) String.format(Locale.GERMANY, "%.0f", v) else String.format(Locale.GERMANY, "%.1f", v)
}

/**
 * Track of a drive on OpenStreetMap tiles (downloaded once, cached), coloured by consumption.
 * Without internet only the track is drawn.
 */
class TrackMapView(context: Context) : View(context) {
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    var rows: List<RecRow> = emptyList()
        set(v) {
            field = v.filter { it.lat != null && it.lng != null }
            invalidate()
        }
    var cursor: Int? = null
        set(v) {
            field = v
            invalidate()
        }
    /** Index into the full row list of the activity; the map maps it to the nearest point by time. */
    var cursorTimeMs: Long? = null
        set(v) {
            field = v
            invalidate()
        }

    private val d = resources.displayMetrics.density
    private val tiles = HashMap<String, Bitmap?>()
    private val pending = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val cacheDir = File(context.cacheDir, "tiles")
    private val seg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f * d
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(160, 0, 0, 0)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 60, 60)
        textSize = 10f * d
    }
    private val textBg = Paint().apply { color = Color.argb(200, 255, 255, 255) }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 14f * d
    }

    companion object {
        private val pool = Executors.newFixedThreadPool(2)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(30, 33, 40))
        if (rows.size < 2) {
            canvas.drawText("Keine GPS-Daten für diese Fahrt", 16 * d, height / 2f, muted)
            return
        }
        val minLat = rows.minOf { it.lat!! }
        val maxLat = rows.maxOf { it.lat!! }
        val minLng = rows.minOf { it.lng!! }
        val maxLng = rows.maxOf { it.lng!! }
        val z = MapMath.fitZoom(minLat, maxLat, minLng, maxLng, width, height)
        val cx = (MapMath.lngToX(minLng, z) + MapMath.lngToX(maxLng, z)) / 2
        val cy = (MapMath.latToY(minLat, z) + MapMath.latToY(maxLat, z)) / 2
        val ox = cx - width / 2.0
        val oy = cy - height / 2.0

        // tiles
        val n = 1 shl z
        val tx0 = floor(ox / MapMath.TILE).toInt()
        val ty0 = floor(oy / MapMath.TILE).toInt()
        val tx1 = floor((ox + width) / MapMath.TILE).toInt()
        val ty1 = floor((oy + height) / MapMath.TILE).toInt()
        for (tx in tx0..tx1) for (ty in ty0..ty1) {
            if (ty < 0 || ty >= n) continue
            val x = ((tx % n) + n) % n
            val bmp = tile(z, x, ty) ?: continue
            val l = (tx * MapMath.TILE - ox).toFloat()
            val t = (ty * MapMath.TILE - oy).toFloat()
            canvas.drawBitmap(bmp, null, RectF(l, t, l + MapMath.TILE, t + MapMath.TILE), tilePaint)
        }

        // track
        val pts = rows.map { (MapMath.lngToX(it.lng!!, z) - ox).toFloat() to (MapMath.latToY(it.lat!!, z) - oy).toFloat() }
        val path = Path()
        pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.first, p.second) else path.lineTo(p.first, p.second) }
        canvas.drawPath(path, outline)
        // Colour from a moving average over ±4 s, so the track changes colour smoothly
        val per100 = rows.map { it.per100() }
        for (i in 1 until pts.size) {
            val window = (maxOf(0, i - 4)..minOf(per100.size - 1, i + 4)).mapNotNull { per100[it] }
            val c = if (per100[i] == null || window.isEmpty()) null else window.average()
            seg.color = c?.let { Theme.smooth(it) } ?: Color.rgb(140, 150, 165) // standing / no value
            canvas.drawLine(pts[i - 1].first, pts[i - 1].second, pts[i].first, pts[i].second, seg)
        }
        dot.color = Theme.GREEN
        canvas.drawCircle(pts.first().first, pts.first().second, 7 * d, dot)
        dot.color = Theme.RED
        canvas.drawCircle(pts.last().first, pts.last().second, 7 * d, dot)

        cursorTimeMs?.let { t ->
            val i = rows.indices.minByOrNull { kotlin.math.abs(rows[it].tMs - t) } ?: return@let
            dot.color = Color.WHITE
            canvas.drawCircle(pts[i].first, pts[i].second, 9 * d, dot)
            dot.color = Color.rgb(37, 99, 235)
            canvas.drawCircle(pts[i].first, pts[i].second, 6 * d, dot)
        }

        // attribution (required by OpenStreetMap)
        val attr = "© OpenStreetMap-Mitwirkende"
        val w = text.measureText(attr)
        canvas.drawRect(width - w - 8 * d, height - 16 * d, width.toFloat(), height.toFloat(), textBg)
        canvas.drawText(attr, width - w - 4 * d, height - 4 * d, text)
    }

    private fun tile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        if (tiles.containsKey(key)) return tiles[key]
        val f = File(cacheDir, "${z}_${x}_$y.png")
        if (f.exists()) {
            val b = BitmapFactory.decodeFile(f.absolutePath)
            tiles[key] = b
            return b
        }
        if (pending.add(key)) {
            pool.execute {
                val b = try {
                    val c = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
                    c.setRequestProperty("User-Agent", "OBD2-Board-App/1.0 (private use)")
                    c.connectTimeout = 8000
                    c.readTimeout = 10000
                    try {
                        if (c.responseCode == 200) {
                            val bytes = c.inputStream.use { it.readBytes() }
                            cacheDir.mkdirs()
                            f.writeBytes(bytes)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        } else null
                    } finally {
                        c.disconnect()
                    }
                } catch (e: Exception) {
                    null
                }
                main.post {
                    tiles[key] = b
                    pending.remove(key)
                    invalidate()
                }
            }
        }
        return null
    }
}
