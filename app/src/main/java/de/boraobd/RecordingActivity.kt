package de.boraobd

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** One recorded drive: curve of a chosen value and the track on a map. */
class RecordingActivity : Activity() {

    companion object {
        const val EXTRA_FILE = "file"
    }

    private lateinit var rows: List<RecRow>
    private lateinit var file: File
    private lateinit var chart: LineChart
    private lateinit var map: TrackMapView
    private val chips = ArrayList<Pair<Channel, TextView>>()

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        file = File(intent.getStringExtra(EXTRA_FILE) ?: run { finish(); return })
        Engine.get(this).recorder.flush()
        rows = Recorder.read(file)
        chart = LineChart(this).apply {
            rows = this@RecordingActivity.rows
            onCursor = { i -> map.cursorTimeMs = i?.let { this@RecordingActivity.rows[it].tMs } }
        }
        map = TrackMapView(this).apply { rows = this@RecordingActivity.rows }
        build()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        build()
    }

    private fun text(s: String, sp: Float, color: Int = Theme.TEXT, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun summary(): String {
        if (rows.isEmpty()) return "Leere Aufzeichnung"
        val minutes = (rows.last().tMs - rows.first().tMs) / 60000.0
        var km = 0.0
        var liters = 0.0
        for (i in 1 until rows.size) {
            val dt = (rows[i].tMs - rows[i - 1].tMs) / 3600000.0
            if (dt > 10.0 / 3600) continue
            km += (rows[i].speed ?: 0.0) * dt
            liters += (rows[i].lph ?: 0.0) * dt
        }
        val avg = if (km > 0.5) String.format(Locale.GERMANY, " · Ø %.1f l/100 km", liters / km * 100) else ""
        val maxC = rows.mapNotNull { it.coolant }.maxOrNull()?.let { " · Kühlwasser max ${it.toInt()} °C" } ?: ""
        return String.format(Locale.GERMANY, "%.1f km · %.0f min · %.2f l", km, minutes, liters) + avg + maxC
    }

    private fun bestSpeed(): String? {
        val bands = Recordings.consumptionBySpeed(rows)
        if (bands.size < 2) return null
        val best = bands.minBy { it.second }
        return "Verbrauch nach Tempo: " + bands.joinToString("  ") {
            String.format(Locale.GERMANY, "%d–%d: %.1f", it.first, it.first + 10, it.second)
        } + String.format(Locale.GERMANY, "\nAm sparsamsten zwischen %d und %d km/h.", best.first, best.first + 10)
    }

    private fun build() {
        val wide = resources.configuration.screenWidthDp >= 760
        val title = file.name.removePrefix("fahrt_").removeSuffix(".csv").let { n ->
            if (n == "demo") "Demo-Fahrt" else try {
                SimpleDateFormat("EEEE, dd.MM.yyyy HH:mm", Locale.GERMANY)
                    .format(SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.GERMANY).parse(n)!!)
            } catch (e: Exception) {
                n
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 18f, bold = true))
            addView(text(summary(), 14f, Theme.MUTED))
            bestSpeed()?.let { addView(text(it, 13f, Theme.MUTED)) }
        }

        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chips.clear()
        for (c in Channel.values()) {
            if (rows.none { c.get(it) != null }) continue
            val t = text(c.label, 14f).apply {
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { select(c) }
            }
            chipRow.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            })
            chips.add(c to t)
        }
        select(chart.channel)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(Button(this@RecordingActivity).apply {
                text = "CSV teilen"
                isAllCaps = false
                setOnClickListener { share("text/csv", file.readText(), file.name) }
            })
            addView(Button(this@RecordingActivity).apply {
                text = "GPX teilen"
                isAllCaps = false
                isEnabled = rows.any { it.lat != null }
                setOnClickListener { share("application/gpx+xml", Recordings.gpx(rows, title), file.name.replace(".csv", ".gpx")) }
            })
            addView(Button(this@RecordingActivity).apply {
                text = "Zurück"
                isAllCaps = false
                setOnClickListener { finish() }
            })
        }

        (chart.parent as? ViewGroup)?.removeView(chart)
        (map.parent as? ViewGroup)?.removeView(map)
        val chartBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(HorizontalScrollView(this@RecordingActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipRow)
            })
            addView(chart, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) })
        }
        val body = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (wide) {
                addView(chartBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f))
                addView(map, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(12) })
            } else {
                addView(chartBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(map, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.BG)
            setPadding(dp(16), dp(10), dp(16), dp(8))
            addView(header)
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
            addView(buttons)
        }
        setContentView(root)
    }

    private fun select(c: Channel) {
        chart.channel = c
        for ((ch, t) in chips) {
            val on = ch == c
            t.setTextColor(if (on) Color.BLACK else Theme.TEXT)
            t.background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(if (on) Theme.GREEN else Theme.CARD)
                setStroke(dp(1), Theme.BORDER)
            }
        }
    }

    private fun share(type: String, content: String, name: String) {
        if (content.length > 400_000) {
            Toast.makeText(this, "Sehr lange Fahrt – es wird nur der Anfang geteilt", Toast.LENGTH_LONG).show()
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType(type)
            .putExtra(Intent.EXTRA_SUBJECT, name)
            .putExtra(Intent.EXTRA_TEXT, content.take(400_000))
        startActivity(Intent.createChooser(send, name))
    }

}
