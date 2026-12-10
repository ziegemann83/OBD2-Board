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
import android.view.ScaleGestureDetector
import android.view.View
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.floor

/** OpenStreetMap tiles with a file cache in cacheDir/tiles (same cache as the trip map). */
class OsmTiles(context: Context, private val onLoaded: () -> Unit) {
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val tiles = HashMap<String, Bitmap?>()
    private val pending = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val cacheDir = File(context.cacheDir, "tiles")

    companion object {
        private val pool = Executors.newFixedThreadPool(2)
        const val MAX_CACHE_BYTES = 25L * 1024 * 1024
        @Volatile private var trimmed = false

        fun cacheFolder(context: Context) = File(context.cacheDir, "tiles")
    }

    init {
        // Once per app start: keep the map cache small (oldest tiles go first)
        if (!trimmed) {
            trimmed = true
            pool.execute { Recorder.trimFolder(cacheDir, MAX_CACHE_BYTES) }
        }
    }

    fun get(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        if (tiles.containsKey(key)) return tiles[key]
        val f = File(cacheDir, "${z}_${x}_$y.png")
        if (f.exists()) {
            val b = BitmapFactory.decodeFile(f.absolutePath)
            tiles[key] = b
            return b
        }
        if (tiles.size > 120) tiles.clear()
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
                    onLoaded()
                }
            }
        }
        return null
    }

    /** Draws the tiles for the view rectangle starting at world pixel (ox, oy). */
    fun draw(canvas: Canvas, z: Int, ox: Double, oy: Double, w: Int, h: Int) {
        val n = 1 shl z
        val tx0 = floor(ox / MapMath.TILE).toInt()
        val ty0 = floor(oy / MapMath.TILE).toInt()
        val tx1 = floor((ox + w) / MapMath.TILE).toInt()
        val ty1 = floor((oy + h) / MapMath.TILE).toInt()
        for (tx in tx0..tx1) for (ty in ty0..ty1) {
            if (ty < 0 || ty >= n) continue
            val x = ((tx % n) + n) % n
            val bmp = get(z, x, ty) ?: continue
            val l = (tx * MapMath.TILE - ox).toFloat()
            val t = (ty * MapMath.TILE - oy).toFloat()
            canvas.drawBitmap(bmp, null, RectF(l, t, l + MapMath.TILE, t + MapMath.TILE), tilePaint)
        }
    }
}

/** Where you use a lot of fuel: every driven track, coloured by consumption. Drag to move, pinch to zoom. */
class HeatMapView(context: Context) : View(context) {
    var tracks: List<List<TrackPoint>> = emptyList()
        set(v) {
            field = v
            fitted = false
            invalidate()
        }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(170, 20, 22, 28)
        strokeWidth = 7f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val seg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val outlinePath = Path()

    private val d = resources.displayMetrics.density
    private val osm = OsmTiles(context) { invalidate() }
    private var z = 13
    private var cx = 0.0
    private var cy = 0.0
    private var fitted = false
    private var lastX = 0f
    private var lastY = 0f
    private var scaleAcc = 1f
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 60, 60)
        textSize = 10f * d
    }
    private val textBg = Paint().apply { color = Color.argb(200, 255, 255, 255) }
    private val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 14f * d
    }

    private val scaler = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleAcc *= detector.scaleFactor
                if (scaleAcc > 1.6f && z < 18) {
                    z++
                    cx *= 2
                    cy *= 2
                    scaleAcc = 1f
                    invalidate()
                } else if (scaleAcc < 0.6f && z > 3) {
                    z--
                    cx /= 2
                    cy /= 2
                    scaleAcc = 1f
                    invalidate()
                }
                return true
            }
        },
    )

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                lastY = e.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (!scaler.isInProgress && e.pointerCount == 1) {
                cx -= (e.x - lastX)
                cy -= (e.y - lastY)
                lastX = e.x
                lastY = e.y
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(i)
                lastY = e.getY(i)
            }
        }
        return true
    }

    fun zoom(delta: Int) {
        val nz = (z + delta).coerceIn(3, 18)
        while (z < nz) { z++; cx *= 2; cy *= 2 }
        while (z > nz) { z--; cx /= 2; cy /= 2 }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(30, 33, 40))
        val all = tracks.flatten()
        if (all.isEmpty()) {
            canvas.drawText("Noch zu wenige Fahrten mit GPS", 16 * d, height / 2f, muted)
            return
        }
        if (!fitted && width > 0) {
            val minLat = all.minOf { it.lat }
            val maxLat = all.maxOf { it.lat }
            val minLng = all.minOf { it.lng }
            val maxLng = all.maxOf { it.lng }
            z = MapMath.fitZoom(minLat, maxLat, minLng, maxLng, width, height)
            cx = (MapMath.lngToX(minLng, z) + MapMath.lngToX(maxLng, z)) / 2
            cy = (MapMath.latToY(minLat, z) + MapMath.latToY(maxLat, z)) / 2
            fitted = true
        }
        val ox = cx - width / 2.0
        val oy = cy - height / 2.0
        osm.draw(canvas, z, ox, oy, width, height)
        // Dark outline first, so the line stands out on the map
        outlinePath.reset()
        for (t in tracks) for (p in t) {
            val x = (MapMath.lngToX(p.lng, z) - ox).toFloat()
            val y = (MapMath.latToY(p.lat, z) - oy).toFloat()
            if (p.newLine) outlinePath.moveTo(x, y) else outlinePath.lineTo(x, y)
        }
        canvas.drawPath(outlinePath, outline)
        // Then each piece in its smoothed consumption colour
        for (t in tracks) {
            var px = 0f
            var py = 0f
            for (p in t) {
                val x = (MapMath.lngToX(p.lng, z) - ox).toFloat()
                val y = (MapMath.latToY(p.lat, z) - oy).toFloat()
                if (!p.newLine) {
                    seg.color = p.per100?.let { Theme.smooth(it) } ?: Color.rgb(140, 150, 165)
                    canvas.drawLine(px, py, x, y, seg)
                }
                px = x
                py = y
            }
        }
        val attr = "© OpenStreetMap-Mitwirkende"
        val w = text.measureText(attr)
        canvas.drawRect(width - w - 8 * d, height - 16 * d, width.toFloat(), height.toFloat(), textBg)
        canvas.drawText(attr, width - w - 4 * d, height - 4 * d, text)
    }
}

/** Shift light: a row of LEDs green → amber → red, all flash red at the shift point. */
class ShiftLightView(context: Context) : View(context) {
    var lit = 0
    var flash = false
    private val n = 10
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(lit: Int, flash: Boolean) {
        if (lit == this.lit && flash == this.flash) return
        this.lit = lit
        this.flash = flash
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val gap = 4 * d
        val w = (width - gap * (n - 1)) / n
        val blinkOn = (System.currentTimeMillis() / 150) % 2 == 0L
        for (i in 0 until n) {
            val base = when {
                i < 4 -> Theme.GREEN
                i < 7 -> Theme.AMBER
                else -> Theme.RED
            }
            p.color = when {
                flash -> if (blinkOn) Theme.RED else Theme.OFF
                i < lit -> base
                else -> Theme.OFF
            }
            val l = i * (w + gap)
            canvas.drawRoundRect(l, 0f, l + w, height.toFloat(), 3 * d, 3 * d, p)
        }
        if (flash) postInvalidateDelayed(150)
    }
}

/** One value over time (engine health): dots and line, date axis, min/max labels. */
class SeriesChart(context: Context) : View(context) {
    var points: List<Pair<Long, Double>> = emptyList()
        set(v) {
            field = v
            invalidate()
        }
    var unit = ""
    var title = ""

    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
        color = Color.rgb(96, 165, 250)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(96, 165, 250) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.MUTED
        textSize = 11f * d
    }
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.TEXT
        textSize = 13f * d
        isFakeBoldText = true
    }
    private val grid = Paint().apply {
        color = Theme.BORDER
        strokeWidth = d
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawText(title, 0f, 14 * d, head)
        val top = 24 * d
        val bottom = height - 16 * d
        val left = 44 * d
        val right = width - 8 * d
        if (points.size < 2) {
            canvas.drawText("Noch zu wenige Messungen (${points.size})", left, (top + bottom) / 2, label)
            return
        }
        var min = points.minOf { it.second }
        var max = points.maxOf { it.second }
        if (max - min < 1e-6) {
            min -= 1
            max += 1
        }
        val pad = (max - min) * 0.1
        min -= pad
        max += pad
        val t0 = points.first().first
        val t1 = points.last().first.coerceAtLeast(t0 + 1)
        fun x(t: Long) = left + (right - left) * ((t - t0).toFloat() / (t1 - t0))
        fun y(v: Double) = bottom - (bottom - top) * ((v - min) / (max - min)).toFloat()
        canvas.drawLine(left, top, left, bottom, grid)
        canvas.drawLine(left, bottom, right, bottom, grid)
        fun f(v: Double) = String.format(Locale.GERMANY, if (max - min < 5) "%.1f" else "%.0f", v)
        canvas.drawText(f(max - pad), 2 * d, top + 10 * d, label)
        canvas.drawText(f(min + pad), 2 * d, bottom, label)
        val df = SimpleDateFormat("dd.MM.yy", Locale.GERMANY)
        canvas.drawText(df.format(Date(t0)), left, height - 2 * d, label)
        val endLabel = df.format(Date(t1))
        canvas.drawText(endLabel, right - label.measureText(endLabel), height - 2 * d, label)
        val path = Path()
        points.forEachIndexed { i, (t, v) -> if (i == 0) path.moveTo(x(t), y(v)) else path.lineTo(x(t), y(v)) }
        canvas.drawPath(path, line)
        points.forEach { (t, v) -> canvas.drawCircle(x(t), y(v), 3 * d, dot) }
        val u = unit
        if (u.isNotEmpty()) canvas.drawText(u, right - label.measureText(u), top + 10 * d, label)
    }
}

/** Eco trainer: centre = as usual, left green = more economical, right red = more than usual. */
class EcoTrainerBar(context: Context) : View(context) {
    var ratio: Double? = null
        set(v) {
            field = v
            invalidate()
        }
    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.OFF }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mid = Paint().apply { color = Theme.MUTED }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, bg)
        val c = width / 2f
        val v = ratio
        if (v != null) {
            // ±40 % fills half the bar
            val f = ((v - 1.0) / 0.4).coerceIn(-1.0, 1.0).toFloat()
            p.color = if (f <= 0) Theme.GREEN else if (f < 0.4f) Theme.AMBER else Theme.RED
            val end = c + f * c
            canvas.drawRoundRect(minOf(c, end), 0f, maxOf(c, end), h, r, r, p)
        }
        canvas.drawRect(c - d, 0f, c + d, h, mid)
    }
}
