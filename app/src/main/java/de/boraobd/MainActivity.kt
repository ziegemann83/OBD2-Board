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
import android.graphics.Color
import android.graphics.Typeface
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
    private lateinit var store: TripStore
    private val calc = FuelCalculator()
    private val realTrip = TripTracker()
    private var demoTrip = TripTracker()
    private val tank = FuelTank()
    private var prices = PriceHistory()
    private val smoothPer100 = Smoother()
    private val smoothLph = Smoother()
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

    private lateinit var bigValue: TextView
    private lateinit var bigUnit: TextView
    private lateinit var tipText: TextView
    private lateinit var warnText: TextView
    private lateinit var bar: BarView
    private lateinit var graph: GraphView
    private lateinit var tripAvg: TextView
    private lateinit var tripInfo: TextView
    private lateinit var rangeText: TextView
    private lateinit var priceText: TextView
    private lateinit var rpmText: TextView
    private lateinit var speedText: TextView
    private lateinit var coolantText: TextView
    private lateinit var voltText: TextView
    private lateinit var status: TextView
    private lateinit var demoButton: Button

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

        setContentView(buildUi())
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
        demoButton.text = if (s is DemoSource) "Demo aus" else "Demo"
        s.start()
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
            source?.shutdown(); source = null
            demoButton.text = "Demo"
            setStatus("Dieses Gerät hat kein Bluetooth", false)
            return
        }
        if (!bt.isEnabled) {
            source?.shutdown(); source = null
            demoButton.text = "Demo"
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
        status.setTextColor(if (ok) GREEN else YELLOW)
    }

    private fun currentPrice(): Double =
        if (autoPrice) prices.weeklyAverage(PriceHistory.epochDay(System.currentTimeMillis())) ?: manualPrice
        else manualPrice

    private fun showSample(s: EngineSample) {
        val now = System.currentTimeMillis()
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
        showWarning(Advisor.warning(s))

        val lph = calc.litersPerHour(s)
        val fuelCut = calc.isFuelCut(s)
        tipText.text = Advisor.tip(s, fuelCut) ?: " "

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
        if (now - lastGraphMs >= 1000) {
            graph.push(graphValue)
            lastGraphMs = now
        }

        if (++samplesSinceSave >= 40) {
            if (!isDemo) saveState()
            samplesSinceSave = 0
        }
        updateTrip()
    }

    private fun showWarning(a: Advice?) {
        if (a == null) {
            warnText.text = " "
            warnText.setBackgroundColor(Color.TRANSPARENT)
            lastAlarm = null
            return
        }
        warnText.text = a.text
        when (a.level) {
            Level.ALARM -> {
                warnText.setTextColor(Color.WHITE)
                warnText.setBackgroundColor(RED)
                if (lastAlarm != a.text) tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 600)
                lastAlarm = a.text
            }
            Level.WARN -> {
                warnText.setTextColor(Color.BLACK)
                warnText.setBackgroundColor(YELLOW)
                lastAlarm = null
            }
            Level.INFO -> {
                warnText.setTextColor(YELLOW)
                warnText.setBackgroundColor(Color.TRANSPARENT)
                lastAlarm = null
            }
        }
    }

    private fun updateTrip() {
        val t = trip
        if (t.active) {
            tripAvg.text = t.avgPer100?.let { "Ø ${fmt(it)} l/100 km" } ?: "Ø – l/100 km"
            tripInfo.text = "${fmt(t.km)} km · ${fmt(t.liters, 2)} l · ${fmt(t.cost, 2)} €"
        } else {
            tripAvg.text = "Ø – l/100 km"
            tripInfo.text = "noch keine Fahrt"
        }
        val fallback = TripStats.summarize(store.load()).avgPer100 ?: 7.0
        val range = tank.rangeKm(fallback)
        rangeText.text = if (range != null) {
            "Reichweite ~${range.toInt()} km (${fmt(tank.restL ?: 0.0, 0)} l)"
        } else {
            "Reichweite: nach Volltanken „Tanken“ tippen"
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
            weekly != null -> "E5 Ø 7 Tage ${fmt(weekly, 3)} € (${prices.daysWithData(today)} Tage)"
            else -> "E5 ${fmt(manualPrice, 3)} € (manuell – $priceInfo)"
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
                    .putExtra(Intent.EXTRA_SUBJECT, "Fahrtenbuch Bora OBD")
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

    private fun text(sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        bigValue = text(110f, Color.WHITE, bold = true).apply {
            text = "–"
            includeFontPadding = false
        }
        bigUnit = text(28f, GREY).apply { text = "l/100 km" }
        tipText = text(19f, GREEN).apply { text = " " }
        warnText = text(19f, YELLOW, bold = true).apply {
            text = " "
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        bar = BarView(this)
        graph = GraphView(this)
        tripAvg = text(30f, Color.WHITE, bold = true)
        tripInfo = text(20f, GREY)
        rangeText = text(20f, Color.WHITE)
        priceText = text(16f, GREY)
        rpmText = text(24f).apply { text = "– U/min" }
        speedText = text(24f).apply { text = "– km/h" }
        coolantText = text(24f).apply { text = "Wasser – °C" }
        voltText = text(24f).apply { text = "– V" }
        status = text(15f, YELLOW).apply { text = "Starte …" }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(20f, GREY).apply { text = "Momentanverbrauch" })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(bigValue)
                addView(bigUnit.apply { setPadding(dp(16), 0, 0, dp(18)) })
            })
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(22)).apply {
                topMargin = dp(6)
            })
            addView(graph, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8)
            })
            addView(tipText)
            addView(warnText)
        }

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), 0, 0, 0)
            addView(text(17f, GREY).apply { text = "Diese Fahrt" })
            addView(tripAvg)
            addView(tripInfo)
            addView(rangeText.apply { setPadding(0, dp(10), 0, 0) })
            addView(priceText.apply { setPadding(0, 0, 0, dp(14)) })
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
            if (isDemo) startAdapter() else startSource(DemoSource(this))
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Fehler") { showDtc() })
            addView(button("Fahrten") { showLogbook() })
            addView(button("Tanken") { showRefuel() })
            addView(button("Adapter") { pickDevice() })
            addView(demoButton)
            addView(button("⚙") { showSettings() })
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(28), dp(16), dp(20), dp(8))
            addView(main, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottom)
        }
    }
}
