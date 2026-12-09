package de.boraobd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Profile(val name: String, val displacementL: Double)

class MainActivity : Activity(), ObdListener {

    companion object {
        private const val REQ_PERMS = 1
        private const val PRICE_REFRESH_MS = 3 * 60 * 60 * 1000L
        /** Below this width (e.g. split screen next to CarPlay) the compact layout is used. */
        private const val COMPACT_BELOW_DP = 760
        private val PROFILES = listOf(
            Profile("VW Bora 1.4 16V (APE)", 1.390),
            Profile("Skoda Octavia 1U 1.6", 1.595),
        )
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var store: TripStore
    private val calc = FuelCalculator()
    private val realTrip = TripTracker()
    private var demoTrip = TripTracker()
    private val tank = FuelTank()
    private var prices = PriceHistory()
    private val smoothPer100 = Smoother()
    private val smoothLph = Smoother()
    private val graphData = GraphData()
    private var lastSampleMs = 0L
    private var lastGraphMs = 0L
    private var samplesSinceSave = 0
    private var source: DataSource? = null
    private var connected = false
    private var profileIndex = 0
    private var manualPrice = 1.75
    private var autoPrice = true
    private var apiKey = ""
    private var priceInfo = ""
    private var lastAlarm: String? = null
    private var dtcDialog: AlertDialog? = null
    private var tone: ToneGenerator? = null
    private var compact: Boolean? = null
    private lateinit var root: FrameLayout

    // Views are created once and re-parented when switching between wide and compact layout.
    private lateinit var statusDot: View
    private lateinit var status: TextView
    private lateinit var profileText: TextView
    private lateinit var priceText: TextView
    private lateinit var bigValue: TextView
    private lateinit var bigUnit: TextView
    private lateinit var segments: SegmentBar
    private lateinit var scaleMax: TextView
    private lateinit var graph: GraphView
    private lateinit var tipText: TextView
    private lateinit var warnText: TextView
    private lateinit var tripAvg: TextView
    private lateinit var tripKm: TextView
    private lateinit var tripL: TextView
    private lateinit var tripCost: TextView
    private lateinit var rangeText: TextView
    private lateinit var rangeSub: TextView
    private lateinit var fuelBar: FillBar
    private lateinit var speedText: TextView
    private lateinit var rpmText: TextView
    private lateinit var coolantText: TextView
    private lateinit var voltText: TextView
    private var demoButton: View? = null

    private val isDemo get() = source is DemoSource
    private val trip get() = if (isDemo) demoTrip else realTrip

    private val ticker = object : Runnable {
        override fun run() {
            if (!isDemo) realTrip.checkTimeout(System.currentTimeMillis())?.let { tripFinished(it) }
            updateTrip()
            ui.postDelayed(this, 5000)
        }
    }

    private val priceRefresher = object : Runnable {
        override fun run() {
            refreshPrice()
            ui.postDelayed(this, PRICE_REFRESH_MS)
        }
    }

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("bora-obd", MODE_PRIVATE)
        store = TripStore(File(filesDir, "fahrten.csv"))
        loadSettings()
        realTrip.restoreState(prefs.getString("tripState", null))
        tank.usedL = prefs.getFloat("tankUsed", 0f).toDouble()
        tank.km = prefs.getFloat("tankKm", 0f).toDouble()
        tank.hasFill = prefs.getBoolean("tankHasFill", false)
        prices = PriceHistory.deserialize(prefs.getString("prices", null))
        tone = try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
        } catch (e: RuntimeException) {
            null
        }

        createViews()
        root = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        setContentView(root)
        applyLayout(resources.configuration.screenWidthDp)

        realTrip.checkTimeout(System.currentTimeMillis())?.let { tripFinished(it) }
        updateTrip()
        updatePriceText()

        val missing = neededPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        } else {
            startAdapter()
        }
        ui.postDelayed(ticker, 5000)
        ui.postDelayed(priceRefresher, 3000)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout(newConfig.screenWidthDp)
    }

    override fun onPause() {
        super.onPause()
        saveState()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        source?.shutdown()
        tone?.release()
        super.onDestroy()
    }

    private fun loadSettings() {
        profileIndex = prefs.getInt("profile", 0).coerceIn(0, PROFILES.size - 1)
        calc.displacementL = PROFILES[profileIndex].displacementL
        calc.calibration = prefs.getFloat("calibration", 1.0f).toDouble()
        manualPrice = prefs.getFloat("price", 1.75f).toDouble()
        autoPrice = prefs.getBoolean("autoPrice", true)
        apiKey = prefs.getString("apiKey", "") ?: ""
        tank.tankSizeL = prefs.getFloat("tankSize", 55f).toDouble()
    }

    private fun saveState() {
        prefs.edit()
            .putString("tripState", realTrip.saveState())
            .putFloat("tankUsed", tank.usedL.toFloat())
            .putFloat("tankKm", tank.km.toFloat())
            .putBoolean("tankHasFill", tank.hasFill)
            .putString("prices", prices.serialize())
            .apply()
    }

    // ---------- Permissions ----------

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun neededPermissions(): List<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (!granted(Manifest.permission.ACCESS_COARSE_LOCATION)) list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        return list
    }

    private fun hasBtPermission() =
        Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (hasBtPermission()) startAdapter() else setStatus("Ohne Bluetooth-Berechtigung geht es nicht", false)
        refreshPrice()
    }

    // ---------- Data sources ----------

    private fun startSource(s: DataSource) {
        source?.shutdown()
        source = s
        connected = false
        lastSampleMs = 0L
        smoothPer100.reset()
        smoothLph.reset()
        if (s is DemoSource) demoTrip = TripTracker()
        updateDemoButton()
        s.start()
    }

    private fun stopSource() {
        source?.shutdown()
        source = null
        updateDemoButton()
    }

    private fun btAdapter(): BluetoothAdapter? =
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @SuppressLint("MissingPermission")
    private fun startAdapter() {
        if (!hasBtPermission()) {
            requestPermissions(neededPermissions().toTypedArray(), REQ_PERMS)
            return
        }
        val bt = btAdapter()
        if (bt == null) {
            stopSource()
            setStatus("Dieses Gerät hat kein Bluetooth", false)
            return
        }
        if (!bt.isEnabled) {
            stopSource()
            setStatus("Bluetooth ist aus – einschalten und „Adapter“ tippen", false)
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
            requestPermissions(neededPermissions().toTypedArray(), REQ_PERMS)
            return
        }
        val bt = btAdapter() ?: return
        val devices = try {
            bt.bondedDevices?.toList().orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (devices.isEmpty()) {
            toast("Kein gekoppeltes Gerät. Adapter erst in den Bluetooth-Einstellungen koppeln (PIN 1234 oder 0000).")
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

    // ---------- ObdListener (called from worker thread) ----------

    override fun onStatus(text: String, connected: Boolean) {
        ui.post {
            this.connected = connected
            setStatus(text, connected)
        }
    }

    override fun onSample(sample: EngineSample) {
        ui.post { showSample(sample) }
    }

    override fun onDtc(result: DtcResult) {
        ui.post { showDtcResult(result) }
    }

    // ---------- Live display ----------

    private fun fmt(v: Double, digits: Int = 1) = String.format(Locale.GERMANY, "%.${digits}f", v)

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun setStatus(text: String, ok: Boolean) {
        status.text = text
        (statusDot.background as? GradientDrawable)?.setColor(if (ok) Theme.GREEN else Theme.AMBER)
    }

    private fun currentPrice(): Double =
        if (autoPrice) prices.weeklyAverage(PriceHistory.epochDay(System.currentTimeMillis())) ?: manualPrice
        else manualPrice

    private fun showSample(s: EngineSample) {
        val now = System.currentTimeMillis()
        val dt = if (lastSampleMs == 0L) 0.0 else (now - lastSampleMs) / 1000.0
        lastSampleMs = now

        speedText.text = s.speedKmh?.let { "${it.toInt()}" } ?: "–"
        rpmText.text = s.rpm?.let { "${it.toInt()}" } ?: "–"
        coolantText.text = s.coolantC?.let { "${it.toInt()}" } ?: "–"
        coolantText.setTextColor(
            when {
                s.coolantC == null -> Theme.MUTED
                s.coolantC >= 105 -> Theme.RED
                s.coolantC < 70 -> Theme.AMBER
                else -> Theme.TEXT
            },
        )
        voltText.text = s.voltage?.let { fmt(it) } ?: "–"
        voltText.setTextColor(
            when {
                s.voltage == null -> Theme.MUTED
                s.rpm != null && s.rpm > 500 && s.voltage < 13.0 -> Theme.RED
                else -> Theme.TEXT
            },
        )
        showWarning(Advisor.warning(s))

        val lph = calc.litersPerHour(s)
        val fuelCut = calc.isFuelCut(s)
        val tip = Advisor.tip(s, fuelCut)
        tipText.text = tip ?: ""
        tipText.visibility = if (tip == null) View.INVISIBLE else View.VISIBLE

        trip.update(now, s.rpm, lph, s.speedKmh, dt, currentPrice())?.let { tripFinished(it) }
        if (!isDemo && lph != null && dt > 0 && dt <= 10) {
            tank.add(lph * dt / 3600.0, (s.speedKmh ?: 0.0) * dt / 3600.0)
        }

        if (lph == null) {
            bigValue.text = "–"
            bigUnit.text = "warte auf Daten"
            return
        }

        val per100 = calc.litersPer100km(lph, s.speedKmh)
        var graphValue = Double.NaN
        if (per100 != null) {
            smoothLph.reset()
            val v = smoothPer100.next(per100)
            graphValue = v
            bigValue.text = fmt(v)
            bigValue.setTextColor(Theme.zone(v))
            bigUnit.text = "l/100 km"
            segments.max = 20.0
            segments.moving = true
            segments.value = v
            scaleMax.text = "20"
        } else {
            smoothPer100.reset()
            val v = smoothLph.next(lph)
            bigValue.text = fmt(v)
            bigValue.setTextColor(Theme.TEXT)
            bigUnit.text = "l/h im Stand"
            segments.max = 4.0
            segments.moving = false
            segments.value = v
            scaleMax.text = "4 l/h"
        }
        if (now - lastGraphMs >= 1000) {
            graphData.push(graphValue)
            graph.refresh()
            lastGraphMs = now
        }

        if (++samplesSinceSave >= 40) {
            if (!isDemo) saveState()
            samplesSinceSave = 0
        }
        updateTrip()
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(999).toFloat()
        setColor(color)
    }

    private fun showWarning(a: Advice?) {
        if (a == null) {
            warnText.visibility = if (compact == true) View.GONE else View.INVISIBLE
            lastAlarm = null
            return
        }
        warnText.visibility = View.VISIBLE
        warnText.text = a.text
        val (fg, bg) = when (a.level) {
            Level.ALARM -> Pair(Color.WHITE, Theme.ALARM_BG)
            Level.WARN -> Pair(Color.BLACK, Theme.AMBER)
            Level.INFO -> Pair(Theme.AMBER, Color.argb(31, 251, 191, 36))
        }
        warnText.setTextColor(fg)
        warnText.background = pill(bg)
        warnText.compoundDrawablesRelative[0]?.setTint(fg)
        if (a.level == Level.ALARM) {
            if (lastAlarm != a.text) tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 600)
            lastAlarm = a.text
        } else {
            lastAlarm = null
        }
    }

    private fun updateTrip() {
        val t = trip
        if (t.active) {
            tripAvg.text = t.avgPer100?.let { fmt(it) } ?: "–"
            tripKm.text = fmt(t.km)
            tripL.text = fmt(t.liters, 2)
            tripCost.text = "${fmt(t.cost, 2)} €"
        } else {
            tripAvg.text = "–"
            tripKm.text = "–"
            tripL.text = "–"
            tripCost.text = "–"
        }
        val fallback = TripStats.summarize(store.load()).avgPer100 ?: 7.0
        val range = tank.rangeKm(fallback)
        val rest = tank.restL
        if (range != null && rest != null) {
            rangeText.text = "~${range.toInt()} km"
            rangeSub.text = " · ${fmt(rest, 0)} l im Tank"
            fuelBar.fraction = rest / tank.tankSizeL
        } else {
            rangeText.text = "–"
            rangeSub.text = " nach Volltanken „Tanken“ tippen"
            fuelBar.fraction = 0.0
        }
    }

    private fun tripFinished(r: TripRecord) {
        store.append(r)
        saveState()
        toast("Fahrt gespeichert: ${fmt(r.km)} km, Ø ${r.avgPer100?.let { fmt(it) } ?: "–"} l/100 km, ${fmt(r.cost, 2)} €")
    }

    // ---------- Fuel price ----------

    @SuppressLint("MissingPermission")
    private fun location(): Pair<Double, Double>? {
        if (granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            val lm = getSystemService(LOCATION_SERVICE) as? LocationManager
            val best = lm?.getProviders(true)
                ?.mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } }
                ?.maxByOrNull { it.time }
            if (best != null) {
                prefs.edit().putFloat("lat", best.latitude.toFloat()).putFloat("lng", best.longitude.toFloat()).apply()
                return Pair(best.latitude, best.longitude)
            }
        }
        if (!prefs.contains("lat")) return null
        return Pair(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lng", 0f).toDouble())
    }

    private fun refreshPrice() {
        if (!autoPrice) {
            updatePriceText()
            return
        }
        if (apiKey.isBlank()) {
            priceInfo = "kein Tankerkönig-Schlüssel"
            updatePriceText()
            return
        }
        val loc = location()
        if (loc == null) {
            priceInfo = "kein Standort"
            updatePriceText()
            return
        }
        val key = apiKey
        Thread {
            try {
                val avg = TankerkoenigClient.fetchE5Average(key, loc.first, loc.second)
                ui.post {
                    prices.add(PriceHistory.epochDay(System.currentTimeMillis()), avg)
                    priceInfo = "heute hier ${fmt(avg, 3)} €"
                    saveState()
                    updatePriceText()
                }
            } catch (e: Exception) {
                ui.post {
                    priceInfo = "Abruf fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
                    updatePriceText()
                }
            }
        }.start()
    }

    private fun updatePriceText() {
        val today = PriceHistory.epochDay(System.currentTimeMillis())
        val weekly = prices.weeklyAverage(today)
        priceText.text = when {
            !autoPrice -> "E5 ${fmt(manualPrice, 3)} € (manuell)"
            weekly != null -> "E5 Ø 7 Tage ${fmt(weekly, 3)} €"
            else -> "E5 ${fmt(manualPrice, 3)} € (manuell)"
        }
    }

    // ---------- Fault codes ----------

    private fun showDtc() {
        val src = source
        if (src == null || !connected) {
            toast("Nicht verbunden – erst Adapter verbinden (oder Demo)")
            return
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Fehlerspeicher Motor")
            .setMessage("Lese Fehlerspeicher …")
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Löschen", null)
            .setNegativeButton("Neu lesen", null)
            .create()
        d.setOnDismissListener { dtcDialog = null }
        d.show()
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { confirmClear() }
        d.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            d.setMessage("Lese Fehlerspeicher …")
            source?.request(Request.READ_DTC)
        }
        dtcDialog = d
        src.request(Request.READ_DTC)
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Fehler löschen?")
            .setMessage(
                "Nur bei stehendem Motor und eingeschalteter Zündung.\n\n" +
                    "Die Fehler kommen wieder, wenn die Ursache nicht behoben ist. " +
                    "Außerdem werden die Prüfbereitschaften (Readiness) zurückgesetzt – " +
                    "kurz vor der HU/AU also nicht löschen.",
            )
            .setPositiveButton("Löschen") { _, _ ->
                dtcDialog?.setMessage("Lösche …")
                source?.request(Request.CLEAR_DTC)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun showDtcResult(r: DtcResult) {
        val d = dtcDialog ?: return
        val sb = StringBuilder()
        if (r.error != null) {
            sb.append(r.error)
        } else {
            if (r.cleared) sb.append("✓ Fehlerspeicher gelöscht.\n\n")
            r.milOn?.let { sb.append(if (it) "Motorkontrollleuchte: AN\n\n" else "Motorkontrollleuchte: aus\n\n") }
            if (r.stored.isEmpty()) {
                sb.append("Keine gespeicherten Fehler.\n")
            } else {
                sb.append("Gespeicherte Fehler:\n")
                r.stored.forEach { sb.append("• $it – ${DtcInfo.describe(it)}\n") }
            }
            if (r.pending.isNotEmpty()) {
                sb.append("\nSporadisch / noch nicht bestätigt:\n")
                r.pending.forEach { sb.append("• $it – ${DtcInfo.describe(it)}\n") }
            }
        }
        d.setMessage(sb.toString().trimEnd())
    }

    // ---------- Logbook ----------

    private fun showLogbook() {
        val records = store.load()
        val now = System.currentTimeMillis()
        val sb = StringBuilder()
        fun line(label: String, s: Summary) {
            sb.append(
                "$label  ${s.trips} Fahrten · ${fmt(s.km, 0)} km · ${fmt(s.liters)} l · " +
                    "Ø ${s.avgPer100?.let { fmt(it) } ?: "–"} · ${fmt(s.cost, 2)} €\n",
            )
        }
        line("Woche ", TripStats.summarize(records, TripStats.startOfWeek(now)))
        line("Monat ", TripStats.summarize(records, TripStats.startOfMonth(now)))
        line("Gesamt", TripStats.summarize(records))
        sb.append("\nLetzte Fahrten:\n")
        val df = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        if (records.isEmpty()) sb.append("noch keine\n")
        records.takeLast(50).asReversed().forEach { r ->
            sb.append(
                "${df.format(Date(r.startMs))}  ${fmt(r.km)} km  ${r.durationS / 60} min  " +
                    "Ø ${r.avgPer100?.let { fmt(it) } ?: "–"}  ${fmt(r.cost, 2)} €\n",
            )
        }
        val tv = TextView(this).apply {
            text = sb.toString()
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Fahrtenbuch")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Als CSV teilen") { _, _ ->
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Fahrtenbuch OBD2 Board")
                    .putExtra(Intent.EXTRA_TEXT, store.csv())
                startActivity(Intent.createChooser(send, "Fahrtenbuch teilen"))
            }
            .show()
    }

    // ---------- Refuel ----------

    private fun showRefuel() {
        val input = EditText(this).apply {
            hint = "z. B. 42,5"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Nach dem Volltanken die getankten Liter vom Beleg eingeben.\n" +
                    "Beim ersten Mal wird nur der Startpunkt gesetzt, danach schlägt die App " +
                    "einen genaueren Korrekturfaktor vor."
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Vollgetankt")
            .setView(box)
            .setPositiveButton("Speichern") { _, _ ->
                val liters = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (liters == null || liters <= 0) {
                    toast("Ungültige Literzahl")
                    return@setPositiveButton
                }
                val appLiters = tank.usedL
                val suggestion = tank.refuel(liters, calc.calibration)
                saveState()
                updateTrip()
                if (suggestion != null && kotlin.math.abs(suggestion - calc.calibration) >= 0.01) {
                    AlertDialog.Builder(this)
                        .setTitle("Korrekturfaktor anpassen?")
                        .setMessage(
                            "Getankt: ${fmt(liters, 2)} l, App hat ${fmt(appLiters, 2)} l berechnet.\n\n" +
                                "Faktor von ${fmt(calc.calibration, 2)} auf ${fmt(suggestion, 2)} ändern?",
                        )
                        .setPositiveButton("Übernehmen") { _, _ ->
                            calc.calibration = suggestion
                            prefs.edit().putFloat("calibration", suggestion.toFloat()).apply()
                        }
                        .setNegativeButton("Nein", null)
                        .show()
                } else {
                    toast("Tank voll – Reichweite wird ab jetzt berechnet")
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Settings ----------

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun label(t: String) = box.addView(TextView(this).apply {
            text = t
            setPadding(0, dp(12), 0, 0)
        })
        fun number(value: String): EditText = EditText(this).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            box.addView(this)
        }

        label("Fahrzeug")
        val group = RadioGroup(this)
        PROFILES.forEachIndexed { i, p ->
            group.addView(RadioButton(this).apply {
                id = 1000 + i
                text = p.name
            })
        }
        group.check(1000 + profileIndex)
        box.addView(group)

        val auto = CheckBox(this).apply {
            text = "Spritpreis automatisch (E5, Ø 7 Tage, Tankstellen im Umkreis 10 km)"
            isChecked = autoPrice
        }
        box.addView(auto)
        label("Tankerkönig-API-Schlüssel (kostenlos auf creativecommons.tankerkoenig.de)")
        val key = EditText(this).apply {
            setText(apiKey)
            setSingleLine(true)
            box.addView(this)
        }
        label("Spritpreis manuell / Ersatz (€/l)")
        val price = number(String.format(Locale.US, "%.3f", manualPrice))
        label("Tankgröße (l)")
        val tankSize = number(String.format(Locale.US, "%.0f", tank.tankSizeL))
        label("Korrekturfaktor Verbrauch")
        val cal = number(String.format(Locale.US, "%.2f", calc.calibration))

        AlertDialog.Builder(this)
            .setTitle("Einstellungen")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Speichern") { _, _ ->
                fun num(e: EditText) = e.text.toString().replace(',', '.').toDoubleOrNull()
                profileIndex = (group.checkedRadioButtonId - 1000).coerceIn(0, PROFILES.size - 1)
                autoPrice = auto.isChecked
                apiKey = key.text.toString().trim()
                num(price)?.takeIf { it in 0.5..5.0 }?.let { manualPrice = it }
                num(tankSize)?.takeIf { it in 20.0..150.0 }?.let { tank.tankSizeL = it }
                num(cal)?.takeIf { it in 0.5..1.5 }?.let { calc.calibration = it }
                calc.displacementL = PROFILES[profileIndex].displacementL
                profileText.text = PROFILES[profileIndex].name
                prefs.edit()
                    .putInt("profile", profileIndex)
                    .putBoolean("autoPrice", autoPrice)
                    .putString("apiKey", apiKey)
                    .putFloat("price", manualPrice.toFloat())
                    .putFloat("tankSize", tank.tankSizeL.toFloat())
                    .putFloat("calibration", calc.calibration.toFloat())
                    .apply()
                updateTrip()
                refreshPrice()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }


    // ---------- Layout (code only, no XML) ----------

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private val numFont: Typeface by lazy { Typeface.create("sans-serif-condensed", Typeface.BOLD) }

    private fun <T : View> T.detached(): T {
        (parent as? ViewGroup)?.removeView(this)
        return this
    }

    private fun text(sizeSp: Float, color: Int = Theme.TEXT, num: Boolean = false, bold: Boolean = false) =
        TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            includeFontPadding = false
            when {
                num -> typeface = numFont
                bold -> typeface = Typeface.DEFAULT_BOLD
            }
        }

    private fun caption(label: String, sizeSp: Float = 12f) = text(sizeSp, Theme.MUTED, bold = true).apply {
        text = label.uppercase(Locale.GERMANY)
        letterSpacing = 0.12f
    }

    private fun cardBg(radiusDp: Int = 16, color: Int = Theme.CARD) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), Theme.BORDER)
    }

    private fun card(vertical: Boolean = true, padH: Int = 16, padV: Int = 12, radius: Int = 16) =
        LinearLayout(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            background = cardBg(radius)
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        }

    private fun icon(res: Int, color: Int = Theme.TEXT, sizeDp: Int = 20): Drawable =
        getDrawable(res)!!.mutate().apply {
            setTint(color)
            setBounds(0, 0, dp(sizeDp), dp(sizeDp))
        }

    private fun ripple(radiusDp: Int = 12) =
        RippleDrawable(ColorStateList.valueOf(Color.argb(50, 255, 255, 255)), cardBg(radiusDp), null)

    /** Big touch button with icon; in compact mode icon only. */
    private fun navButton(iconRes: Int, label: String, iconOnly: Boolean, onClick: () -> Unit): View {
        val v: View = if (iconOnly) {
            ImageButton(this).apply {
                setImageDrawable(icon(iconRes, sizeDp = 22))
                contentDescription = label
                scaleType = android.widget.ImageView.ScaleType.CENTER
            }
        } else {
            Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(Theme.TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setCompoundDrawablesRelative(icon(iconRes), null, null, null)
                compoundDrawablePadding = dp(8)
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                stateListAnimator = null
            }
        }
        v.background = ripple()
        v.minimumHeight = dp(48)
        v.setOnClickListener { onClick() }
        return v
    }

    private fun updateDemoButton() {
        val b = demoButton ?: return
        val label = if (isDemo) "Demo aus" else "Demo"
        val res = if (isDemo) R.drawable.ic_stop else R.drawable.ic_play
        when (b) {
            is Button -> {
                b.text = label
                b.setCompoundDrawablesRelative(icon(res), null, null, null)
            }
            is ImageButton -> b.setImageDrawable(icon(res, sizeDp = 22))
        }
        b.contentDescription = label
    }

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun createViews() {
        statusDot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Theme.AMBER) } }
        status = text(15f, Color.rgb(180, 186, 198)).apply {
            text = "Starte …"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        profileText = text(15f, Color.rgb(180, 186, 198)).apply { text = PROFILES[profileIndex].name }
        priceText = text(14f, Theme.TEXT).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Theme.CARD)
                setStroke(dp(1), Theme.BORDER)
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        bigValue = text(100f, Theme.TEXT, num = true).apply { text = "–" }
        bigUnit = text(24f, Theme.MUTED).apply { text = "l/100 km" }
        segments = SegmentBar(this)
        scaleMax = text(12f, Color.rgb(107, 114, 128), num = true).apply { text = "20" }
        graph = GraphView(this, graphData)
        tipText = text(16f, Theme.GREEN).apply {
            setCompoundDrawablesRelative(icon(R.drawable.ic_bulb, Theme.GREEN, 18), null, null, null)
            compoundDrawablePadding = dp(8)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.INVISIBLE
        }
        warnText = text(14f, Color.WHITE, bold = true).apply {
            setCompoundDrawablesRelative(icon(R.drawable.ic_alert, Color.WHITE, 16), null, null, null)
            compoundDrawablePadding = dp(6)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.INVISIBLE
        }
        tripAvg = text(26f, num = true).apply { text = "–" }
        tripKm = text(22f, num = true).apply { text = "–" }
        tripL = text(22f, num = true).apply { text = "–" }
        tripCost = text(22f, num = true).apply { text = "–" }
        rangeText = text(24f, num = true).apply { text = "–" }
        rangeSub = text(14f, Theme.MUTED)
        fuelBar = FillBar(this)
        speedText = text(26f, num = true).apply { text = "–" }
        rpmText = text(26f, num = true).apply { text = "–" }
        coolantText = text(26f, num = true).apply { text = "–" }
        voltText = text(26f, num = true).apply { text = "–" }
    }

    /** Wide layout for full screen, compact layout for split screen next to CarPlay. */
    private fun applyLayout(widthDp: Int) {
        val c = widthDp in 1 until COMPACT_BELOW_DP
        if (compact == c) return
        compact = c
        bigValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (c) 76f else 96f)
        bigUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (c) 20f else 24f)
        root.removeAllViews()
        root.addView(if (c) buildCompact() else buildWide())
        updateDemoButton()
        if (warnText.visibility != View.VISIBLE) warnText.visibility = if (c) View.GONE else View.INVISIBLE
    }

    private fun valueWithUnit(value: TextView, unit: String, unitSp: Float = 14f) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(value.detached())
        addView(text(unitSp, Theme.MUTED).apply {
            text = " $unit"
            setPadding(0, 0, 0, dp(2))
        })
    }

    private fun tile(label: String, value: TextView, unit: String) = card(padH = 14, padV = 8, radius = 14).apply {
        addView(caption(label, 11f))
        addView(valueWithUnit(value, unit), lp(WRAP, WRAP).apply { topMargin = dp(4) })
    }

    private fun stat(value: TextView, label: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(value.detached())
        addView(text(13f, Theme.MUTED).apply { text = label })
    }

    private fun scaleRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val grey = Color.rgb(107, 114, 128)
        listOf("0", "5", "10", "15").forEach { s ->
            addView(text(12f, grey, num = true).apply { text = s })
            addView(View(this@MainActivity), lp(0, 1, 1f))
        }
        addView(scaleMax.detached())
    }

    private fun bigRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(bigValue.detached())
        addView(bigUnit.detached(), lp(WRAP, WRAP).apply {
            leftMargin = dp(14)
            bottomMargin = dp(10)
        })
    }

    private fun tripCard(withAvgColumn: Boolean) = card().apply {
        if (!withAvgColumn) {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(caption("Diese Fahrt"), lp(0, WRAP, 1f))
                addView(valueWithUnit(tripAvg, "l/100 km Ø", 15f))
            })
        } else {
            addView(caption("Diese Fahrt"))
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            if (withAvgColumn) addView(stat(tripAvg, "Ø l/100 km"), lp(0, WRAP, 1f))
            addView(stat(tripKm, "km"), lp(0, WRAP, 1f))
            if (!withAvgColumn) addView(stat(tripL, "Liter"), lp(0, WRAP, 1f))
            addView(stat(tripCost, "Kosten"), lp(0, WRAP, 1f))
        }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
    }

    private fun navRow(iconOnly: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val gap = dp(if (iconOnly) 6 else 10)
        fun add(v: View, weight: Float = 1f, fixedDp: Int = 0) {
            val p = if (fixedDp > 0) lp(dp(fixedDp), dp(48)) else lp(0, dp(48), weight)
            if (childCount > 0) p.leftMargin = gap
            addView(v, p)
        }
        add(navButton(R.drawable.ic_engine, "Fehler", iconOnly) { showDtc() })
        add(navButton(R.drawable.ic_list, "Fahrten", iconOnly) { showLogbook() })
        add(navButton(R.drawable.ic_fuel, "Tanken", iconOnly) { showRefuel() })
        add(navButton(R.drawable.ic_bt, "Adapter", iconOnly) { pickDevice() })
        demoButton = navButton(R.drawable.ic_play, "Demo", iconOnly) {
            if (isDemo) startAdapter() else startSource(DemoSource(this@MainActivity))
        }
        add(demoButton!!)
        val settings = navButton(R.drawable.ic_settings, "Einstellungen", true) { showSettings() }
        if (iconOnly) add(settings) else add(settings, fixedDp = 64)
    }

    private fun buildWide(): View {
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot.detached(), lp(dp(10), dp(10)).apply { rightMargin = dp(10) })
            addView(status.detached(), lp(0, WRAP, 1f))
            addView(profileText.detached(), lp(WRAP, WRAP).apply { rightMargin = dp(10) })
            addView(priceText.detached())
        }

        val hero = card(padH = 20, padV = 16).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(caption("Momentanverbrauch"), lp(0, WRAP, 1f))
                addView(warnText.detached(), lp(WRAP, WRAP).apply { leftMargin = dp(12) })
            }, lp(MATCH, dp(28)))
            addView(bigRow(), lp(MATCH, WRAP).apply { topMargin = dp(2) })
            addView(segments.detached(), lp(MATCH, dp(14)).apply { topMargin = dp(6) })
            addView(scaleRow(), lp(MATCH, WRAP).apply { topMargin = dp(3) })
            addView(graph.detached(), lp(MATCH, 0, 1f).apply { topMargin = dp(8) })
            addView(tipText.detached(), lp(MATCH, dp(26)).apply { topMargin = dp(4) })
        }

        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fun row(a: View, b: View) = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(a, lp(0, WRAP, 1f))
                addView(b, lp(0, WRAP, 1f).apply { leftMargin = dp(10) })
            }
            addView(row(tile("Geschwindigkeit", speedText, "km/h"), tile("Drehzahl", rpmText, "U/min")))
            addView(
                row(tile("Kühlwasser", coolantText, "°C"), tile("Batterie", voltText, "V")),
                lp(MATCH, WRAP).apply { topMargin = dp(10) },
            )
        }

        val range = card(padV = 10).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(caption("Reichweite"), lp(0, WRAP, 1f))
                addView(rangeText.detached())
                addView(rangeSub.detached(), lp(WRAP, WRAP).apply { bottomMargin = dp(2) })
            })
            addView(fuelBar.detached(), lp(MATCH, dp(8)).apply { topMargin = dp(8) })
        }

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tripCard(withAvgColumn = false))
            addView(tiles, lp(MATCH, WRAP).apply { topMargin = dp(10) })
            addView(range, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        }

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(hero, lp(0, MATCH, 1.55f))
            addView(right, lp(0, MATCH, 1f).apply { leftMargin = dp(16) })
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(top, lp(MATCH, dp(28)))
            addView(main, lp(MATCH, 0, 1f).apply { topMargin = dp(10) })
            addView(navRow(iconOnly = false), lp(MATCH, WRAP).apply { topMargin = dp(10) })
        }
    }

    private fun buildCompact(): View {
        val hero = card(padH = 16, padV = 12).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(statusDot.detached(), lp(dp(8), dp(8)).apply { rightMargin = dp(8) })
                addView(status.detached(), lp(0, WRAP, 1f))
            })
            addView(warnText.detached(), lp(WRAP, WRAP).apply { topMargin = dp(8) })
            addView(bigRow(), lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(segments.detached(), lp(MATCH, dp(12)).apply { topMargin = dp(6) })
            addView(tipText.detached(), lp(MATCH, dp(26)).apply { topMargin = dp(6) })
        }

        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tile("Kühlwasser", coolantText, "°C"), lp(0, WRAP, 1f))
            addView(tile("Batterie", voltText, "V"), lp(0, WRAP, 1f).apply { leftMargin = dp(8) })
        }

        // Content scrolls if the window is low; the buttons stay at the bottom.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hero)
            addView(tripCard(withAvgColumn = true), lp(MATCH, WRAP).apply { topMargin = dp(8) })
            addView(tiles, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        }
        // Graph, range and the other tiles are not shown here; they keep updating detached.
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(ScrollView(this@MainActivity).apply {
                isVerticalScrollBarEnabled = false
                addView(content)
            }, lp(MATCH, 0, 1f))
            addView(navRow(iconOnly = true), lp(MATCH, WRAP).apply { topMargin = dp(8) })
        }
    }
}
