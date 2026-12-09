package de.boraobd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

data class Profile(val name: String, val displacementL: Double)

class MainActivity : Activity(), ObdListener {

    companion object {
        private const val REQ_BT = 1
        private val PROFILES = listOf(
            Profile("VW Bora 1.4 16V (APE)", 1.390),
            Profile("Skoda Octavia 1U 1.6", 1.595),
        )
        private val GREEN = Color.rgb(76, 217, 100)
        private val YELLOW = Color.rgb(255, 204, 0)
        private val RED = Color.rgb(255, 69, 58)
        private val GREY = Color.rgb(150, 150, 160)
        private val BG = Color.rgb(14, 14, 18)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private val calc = FuelCalculator()
    private val trip = Trip()
    private val smoothPer100 = Smoother()
    private val smoothLph = Smoother()
    private var lastSampleMs = 0L
    private var samplesSinceSave = 0
    private var source: DataSource? = null
    private var profileIndex = 0

    private lateinit var bigValue: TextView
    private lateinit var bigUnit: TextView
    private lateinit var hint: TextView
    private lateinit var bar: BarView
    private lateinit var tripAvg: TextView
    private lateinit var tripInfo: TextView
    private lateinit var rpmText: TextView
    private lateinit var speedText: TextView
    private lateinit var coolantText: TextView
    private lateinit var voltText: TextView
    private lateinit var status: TextView
    private lateinit var calibText: TextView
    private lateinit var demoButton: Button
    private lateinit var profileButton: Button

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("bora-obd", MODE_PRIVATE)
        trip.liters = prefs.getFloat("tripLiters", 0f).toDouble()
        trip.km = prefs.getFloat("tripKm", 0f).toDouble()
        calc.calibration = prefs.getFloat("calibration", 1.0f).toDouble()
        profileIndex = prefs.getInt("profile", 0).coerceIn(0, PROFILES.size - 1)
        calc.displacementL = PROFILES[profileIndex].displacementL
        setContentView(buildUi())
        updateCalibText()
        updateTrip()
        startAdapter()
    }

    override fun onPause() {
        super.onPause()
        saveTrip()
    }

    override fun onDestroy() {
        source?.shutdown()
        super.onDestroy()
    }

    // ---------- Data sources ----------

    private fun startSource(s: DataSource) {
        source?.shutdown()
        source = s
        lastSampleMs = 0L
        smoothPer100.reset()
        smoothLph.reset()
        demoButton.text = if (s is DemoSource) "Demo beenden" else "Demo"
        s.start()
    }

    private fun hasBtPermission() =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun btAdapter(): BluetoothAdapter? =
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @SuppressLint("MissingPermission")
    private fun startAdapter() {
        if (!hasBtPermission()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
            return
        }
        val bt = btAdapter()
        if (bt == null) {
            setStatus("Dieses Gerät hat kein Bluetooth", false)
            return
        }
        if (!bt.isEnabled) {
            setStatus("Bluetooth ist aus – bitte einschalten und „Adapter“ tippen", false)
            return
        }
        val address = prefs.getString("address", null)
        if (address == null) {
            pickDevice()
            return
        }
        startSource(ElmBluetoothSource(bt, address, this))
    }

    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        if (!hasBtPermission()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
            return
        }
        val bt = btAdapter() ?: return
        val devices = try {
            bt.bondedDevices?.toList().orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (devices.isEmpty()) {
            Toast.makeText(
                this,
                "Kein gekoppeltes Gerät. Adapter erst in den Bluetooth-Einstellungen koppeln (PIN 1234 oder 0000).",
                Toast.LENGTH_LONG,
            ).show()
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        val names = devices.map { "${it.name ?: "Unbekannt"}  (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("OBD-Adapter wählen")
            .setItems(names) { _, i ->
                prefs.edit().putString("address", devices[i].address).apply()
                startAdapter()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startAdapter()
            } else {
                setStatus("Ohne Bluetooth-Berechtigung geht es nicht", false)
            }
        }
    }

    // ---------- ObdListener (called from worker thread) ----------

    override fun onStatus(text: String, connected: Boolean) {
        ui.post { setStatus(text, connected) }
    }

    override fun onSample(sample: EngineSample) {
        ui.post { showSample(sample) }
    }

    // ---------- Display ----------

    private fun fmt(v: Double, digits: Int = 1) = String.format(Locale.GERMANY, "%.${digits}f", v)

    private fun setStatus(text: String, connected: Boolean) {
        status.text = text
        status.setTextColor(if (connected) GREEN else YELLOW)
    }

    private fun showSample(s: EngineSample) {
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastSampleMs == 0L) 0.0 else (now - lastSampleMs) / 1000.0
        lastSampleMs = now

        rpmText.text = s.rpm?.let { "${it.toInt()} U/min" } ?: "– U/min"
        speedText.text = s.speedKmh?.let { "${it.toInt()} km/h" } ?: "– km/h"
        coolantText.text = s.coolantC?.let { "Wasser ${it.toInt()} °C" } ?: "Wasser – °C"
        coolantText.setTextColor(
            when {
                s.coolantC == null -> GREY
                s.coolantC >= 105 -> RED
                s.coolantC < 70 -> YELLOW
                else -> Color.WHITE
            },
        )
        voltText.text = s.voltage?.let { "${fmt(it)} V" } ?: "– V"
        voltText.setTextColor(
            when {
                s.voltage == null -> GREY
                s.rpm != null && s.rpm > 500 && s.voltage < 13.0 -> RED
                else -> Color.WHITE
            },
        )

        val lph = calc.litersPerHour(s)
        if (lph == null) {
            bigValue.text = "–"
            hint.text = "Warte auf Daten …"
            return
        }
        trip.add(lph, s.speedKmh ?: 0.0, dt)

        val fuelCut = calc.isFuelCut(s)
        val per100 = calc.litersPer100km(lph, s.speedKmh)
        if (per100 != null) {
            smoothLph.reset()
            val v = smoothPer100.next(per100)
            bigValue.text = fmt(v)
            bigUnit.text = "l/100 km"
            bar.max = 20.0
            bar.value = v
            val c = when {
                v < 6.5 -> GREEN
                v < 10.0 -> YELLOW
                else -> RED
            }
            bigValue.setTextColor(c)
            bar.barColor = c
        } else {
            smoothPer100.reset()
            val v = smoothLph.next(lph)
            bigValue.text = fmt(v)
            bigUnit.text = "l/h (Stand)"
            bar.max = 4.0
            bar.value = v
            bigValue.setTextColor(Color.WHITE)
            bar.barColor = GREY
        }
        hint.text = if (fuelCut) "Schubabschaltung – 0 Verbrauch" else " "

        if (++samplesSinceSave >= 40) {
            saveTrip()
            samplesSinceSave = 0
        }
        updateTrip()
    }

    private fun updateTrip() {
        tripAvg.text = trip.averagePer100km?.let { "Ø ${fmt(it)} l/100 km" } ?: "Ø – l/100 km"
        tripInfo.text = "${fmt(trip.km)} km · ${fmt(trip.liters, 2)} l"
    }

    private fun updateCalibText() {
        calibText.text = "Korrektur ${fmt(calc.calibration, 2)}"
    }

    private fun saveTrip() {
        prefs.edit()
            .putFloat("tripLiters", trip.liters.toFloat())
            .putFloat("tripKm", trip.km.toFloat())
            .apply()
    }

    // ---------- Layout (code only, no XML) ----------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        bigValue = text(130f, Color.WHITE, bold = true).apply { text = "–"; includeFontPadding = false }
        bigUnit = text(30f, GREY).apply { text = "l/100 km" }
        hint = text(20f, GREEN).apply { text = " " }
        bar = BarView(this)
        tripAvg = text(34f, Color.WHITE, bold = true)
        tripInfo = text(22f, GREY)
        rpmText = text(26f).apply { text = "– U/min" }
        speedText = text(26f).apply { text = "– km/h" }
        coolantText = text(26f).apply { text = "Wasser – °C" }
        voltText = text(26f).apply { text = "– V" }
        status = text(16f, YELLOW).apply { text = "Starte …" }
        calibText = text(18f, GREY)

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(text(22f, GREY).apply { text = "Momentanverbrauch" })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(bigValue)
                addView(bigUnit.apply { setPadding(dp(16), 0, 0, dp(22)) })
            })
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26)).apply {
                topMargin = dp(8)
            })
            addView(hint.apply { setPadding(0, dp(8), 0, 0) })
        }

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), 0, 0, 0)
            addView(text(18f, GREY).apply { text = "Seit Reset" })
            addView(tripAvg)
            addView(tripInfo.apply { setPadding(0, 0, 0, dp(20)) })
            addView(speedText)
            addView(rpmText)
            addView(coolantText)
            addView(voltText)
        }

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 2f))
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }

        demoButton = button("Demo") {
            if (source is DemoSource) startAdapter() else startSource(DemoSource(this))
        }
        profileButton = button(PROFILES[profileIndex].name) {
            profileIndex = (profileIndex + 1) % PROFILES.size
            prefs.edit().putInt("profile", profileIndex).apply()
            calc.displacementL = PROFILES[profileIndex].displacementL
            profileButton.text = PROFILES[profileIndex].name
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Adapter") { pickDevice() })
            addView(demoButton)
            addView(button("Trip ↺") {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Durchschnitt und Strecke zurücksetzen?")
                    .setPositiveButton("Zurücksetzen") { _, _ ->
                        trip.reset(); saveTrip(); updateTrip()
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            })
            addView(profileButton)
            addView(button("−") { changeCalibration(-0.02) })
            addView(calibText.apply { setPadding(dp(8), 0, dp(8), 0) })
            addView(button("+") { changeCalibration(+0.02) })
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(32), dp(20), dp(24), dp(12))
            addView(main, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottom)
        }
    }

    private fun changeCalibration(delta: Double) {
        calc.calibration = (calc.calibration + delta).coerceIn(0.5, 1.5)
        prefs.edit().putFloat("calibration", calc.calibration.toFloat()).apply()
        updateCalibText()
    }
}
