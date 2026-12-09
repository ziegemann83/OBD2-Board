package de.boraobd

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What a dashboard tile can show (chosen by long-pressing a tile). */
enum class TileKind(val label: String, val unit: String) {
    SPEED("Geschwindigkeit", "km/h"),
    RPM("Drehzahl", "U/min"),
    GEAR("Gang", ""),
    COOLANT("Kühlwasser", "°C"),
    VOLTAGE("Batterie", "V"),
    IAT("Ansaugluft", "°C"),
    MAP("Saugrohrdruck", "kPa"),
    THROTTLE("Drosselklappe", "%"),
    TRIM("Gemischkorrektur", "%"),
    LPH("Verbrauch", "l/h"),
    TRIP_TIME("Fahrzeit", "min"),
    ;

    companion object {
        fun of(name: String) = values().firstOrNull { it.name == name } ?: SPEED
    }
}

/** Screen only: shows what [Engine] measures and passes input on to it. */
class MainActivity : Activity(), EngineListener {

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_BACKUP_SAVE = 2
        private const val REQ_BACKUP_LOAD = 3
        /** Below this width (e.g. split screen next to CarPlay) the compact layout is used. */
        private const val COMPACT_BELOW_DP = 760
    }

    private lateinit var engine: Engine
    private var lastAlarm: String? = null
    private var tone: ToneGenerator? = null
    private var compact: Boolean? = null
    private lateinit var root: FrameLayout

    // Open dialogs that receive results from the adapter
    private var dtcDialog: AlertDialog? = null
    private var liveDialog: AlertDialog? = null
    private var readinessDialog: AlertDialog? = null
    private var accelDialog: AlertDialog? = null
    private var lambdaDialog: AlertDialog? = null
    private var stationsDialog: AlertDialog? = null
    private var adapterDialog: AlertDialog? = null
    private var vehicleDialogShown = false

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
    // Four configurable tiles: value, caption and unit per slot
    private val slotValue = arrayOfNulls<TextView>(4)
    private val slotCaption = arrayOfNulls<TextView>(4)
    private val slotUnit = arrayOfNulls<TextView>(4)
    private var demoButton: View? = null

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = Engine.get(this)
        tone = try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
        } catch (e: RuntimeException) {
            null
        }
        createViews()
        root = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        setContentView(root)
        applyLayout(resources.configuration.screenWidthDp)

        val missing = neededPermissions()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS) else connect()
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
        engine.activityVisible = true
        setStatus(engine.statusText, engine.statusOk)
        engine.lastLive?.let { render(it) }
        updateTrip()
        onSettingsChanged()
        engine.pendingVehicle?.let { askVehicle(it) }
        autoCheckUpdate()
    }

    override fun onStop() {
        engine.activityVisible = false
        engine.removeListener(this)
        engine.saveState()
        super.onStop()
    }

    override fun onDestroy() {
        tone?.release()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout(newConfig.screenWidthDp)
    }

    // ---------- Permissions and connection ----------

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun neededPermissions(): List<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (!granted(Manifest.permission.ACCESS_COARSE_LOCATION)) list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        connect()
        engine.ensureGps()
        engine.refreshPrice()
    }

    /** Starts the background service and the connection; asks for the adapter if none is set. */
    private fun connect() {
        if (!engine.hasBtPermission()) {
            setStatus("Ohne Bluetooth-Berechtigung geht es nicht", false)
            return
        }
        ObdService.start(this)
        if (engine.start() == Engine.StartResult.NO_DEVICE) pickDevice()
    }

    private fun pickDevice() {
        if (!engine.hasBtPermission()) {
            requestPermissions(neededPermissions().toTypedArray(), REQ_PERMS)
            return
        }
        val bt = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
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
        val names = devices.map {
            val n = try { it.name } catch (e: SecurityException) { null }
            "${n ?: "Unbekannt"}  (${it.address})"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("OBD-Adapter wählen")
            .setItems(names) { _, i ->
                engine.setAdapter(devices[i].address)
                ObdService.start(this)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- EngineListener ----------

    override fun onLive(state: LiveState) = render(state)

    override fun onStatus(text: String, ok: Boolean) = setStatus(text, ok)

    override fun onTripChanged() = updateTrip()

    override fun onTripFinished(r: TripRecord) {
        val eco = if (r.eco >= 0) ", Eco ${r.eco}/100" else ""
        val hints = engine.lastEcoHints.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "\nTipp: ") ?: ""
        toast("Fahrt gespeichert: ${fmt(r.km)} km, Ø ${r.avgPer100?.let { fmt(it) } ?: "–"} l/100 km, ${fmt(r.cost, 2)} €$eco$hints")
        updateTrip()
    }

    override fun onLambda(progress: Double, result: LambdaTest.Result?, error: String?) {
        val d = lambdaDialog ?: return
        d.setMessage(
            when {
                error != null -> error
                result != null -> result.verdict + "\n\n" +
                    "Messbereich ${fmt(result.min, 2)}–${fmt(result.max, 2)} V, ${fmt(result.switchesPer10s)} Wechsel pro 10 s, " +
                    "${result.samples} Messwerte."
                else -> "Messe … ${(progress * 100).toInt()} %\nDrehzahl um 2500 U/min halten."
            },
        )
    }

    override fun onAdapterCheck(result: AdapterCheck.Result) {
        adapterDialog?.setMessage(result.lines.joinToString("\n"))
    }

    override fun onStations(list: List<Station>?, error: String?) {
        val d = stationsDialog ?: return
        d.dismiss()
        if (list == null) toast("Abruf fehlgeschlagen: $error") else showStations()
    }

    override fun onSettingsChanged() {
        priceText.text = engine.priceLabel()
        profileText.text = PROFILES[engine.profileIndex].name
        updateDemoButton()
    }

    override fun onVehicleUnknown(fingerprint: String) = askVehicle(fingerprint)

    override fun onDtc(r: DtcResult) = showDtcResult(r)

    override fun onLiveValues(values: List<LiveValue>?, error: String?) {
        val d = liveDialog ?: return
        d.setMessage(
            error ?: if (values.isNullOrEmpty()) "Keine Werte." else values.joinToString("\n") { "${it.name}:  ${it.value}" },
        )
    }

    override fun onReadiness(r: Readiness?, error: String?) {
        val d = readinessDialog ?: return
        if (r == null) {
            d.setMessage(error ?: "Keine Daten.")
            return
        }
        val sb = StringBuilder()
        sb.append(
            if (r.ready && !r.milOn) "✓ Alle Prüfungen abgeschlossen – AU per OBD sollte durchgehen.\n\n"
            else "✗ Noch nicht bereit für die AU.\n\n",
        )
        if (r.milOn) sb.append("Motorkontrollleuchte AN (${r.dtcCount} Fehler) – erst Fehler beheben.\n\n")
        r.items.filter { it.supported }.forEach {
            sb.append(if (it.complete) "✓ " else "✗ ").append(it.name)
                .append(if (it.complete) "" else " – noch nicht geprüft").append('\n')
        }
        if (r.incomplete.isNotEmpty()) {
            sb.append(
                "\nNicht abgeschlossene Prüfungen laufen nach einigen Tagen normaler Fahrt " +
                    "(Stadt, Landstraße, Leerlauf, Motor ganz warm) von selbst durch.",
            )
        }
        d.setMessage(sb.toString().trimEnd())
    }

    override fun onAccel(state: AccelTimer.State, resultS: Double?) {
        val d = accelDialog ?: return
        d.setMessage(
            when (state) {
                AccelTimer.State.WAIT_STOP -> "Bitte anhalten …"
                AccelTimer.State.READY -> "Bereit – losfahren, wenn es sicher und erlaubt ist."
                AccelTimer.State.RUNNING -> "Messung läuft …"
                AccelTimer.State.DONE -> "0–100 km/h: ${resultS?.let { fmt(it) } ?: "–"} s\n" +
                    "Bestwert: ${engine.bestAccel()?.let { fmt(it) } ?: "–"} s\n\n" +
                    "Genauigkeit etwa ±0,3 s (die K-Leitung liefert nur wenige Messpunkte pro Sekunde)."
            },
        )
    }

    // ---------- Live display ----------

    private fun fmt(v: Double, digits: Int = 1) = String.format(Locale.GERMANY, "%.${digits}f", v)

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun setStatus(text: String, ok: Boolean) {
        status.text = text
        (statusDot.background as? GradientDrawable)?.setColor(if (ok) Theme.GREEN else Theme.AMBER)
    }

    private fun render(st: LiveState) {
        val s = st.sample
        for (i in 0 until 4) {
            val (txt, color) = tileValue(TileKind.of(engine.tiles[i]), st)
            slotValue[i]?.text = txt
            slotValue[i]?.setTextColor(color)
        }
        showWarning(st.warning)
        tipText.text = st.tip ?: ""
        tipText.visibility = if (st.tip == null) View.INVISIBLE else View.VISIBLE

        val v = st.value
        if (v == null) {
            bigValue.text = "–"
            bigValue.setTextColor(Theme.TEXT)
            bigUnit.text = "warte auf Daten"
        } else if (st.moving) {
            bigValue.text = fmt(v)
            bigValue.setTextColor(Theme.zone(v))
            bigUnit.text = "l/100 km"
            segments.max = 20.0
            segments.moving = true
            segments.value = v
            segments.invalidate()
            scaleMax.text = "20"
        } else {
            bigValue.text = fmt(v)
            bigValue.setTextColor(Theme.TEXT)
            bigUnit.text = "l/h im Stand"
            segments.max = 4.0
            segments.moving = false
            segments.value = v
            segments.invalidate()
            scaleMax.text = "4 l/h"
        }
        graph.refresh()
        updateTrip()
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
        warnText.background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(bg)
        }
        warnText.compoundDrawablesRelative[0]?.setTint(fg)
        if (a.level == Level.ALARM) {
            if (lastAlarm != a.text) tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 600)
            lastAlarm = a.text
        } else {
            lastAlarm = null
        }
    }

    private fun updateTrip() {
        val t = engine.trip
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
        val range = engine.rangeKm()
        val rest = engine.tank.restL
        if (range != null && rest != null) {
            rangeText.text = "~${range.toInt()} km"
            rangeSub.text = " · ${fmt(rest, 0)} l im Tank"
            fuelBar.fraction = rest / engine.tank.tankSizeL
        } else {
            rangeText.text = "–"
            rangeSub.text = " nach Volltanken „Tanken“ tippen"
            fuelBar.fraction = 0.0
        }
        fuelBar.invalidate()
    }

    // ---------- Dialog helpers ----------

    private fun monoText(s: String) = TextView(this).apply {
        text = s
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dp(24), dp(12), dp(24), dp(12))
        setTextIsSelectable(true)
    }

    private fun share(subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, subject))
    }

    private fun needConnection(): Boolean {
        if (engine.connected) return true
        toast("Nicht verbunden – erst Adapter verbinden (oder Demo starten)")
        return false
    }

    /** Dialog whose message is filled in later by the adapter; the extra button sends [r] again. */
    private fun requestDialog(title: String, r: Request, again: String): AlertDialog {
        val d = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Lese vom Steuergerät …")
            .setPositiveButton("Schließen", null)
            .setNegativeButton(again, null)
            .create()
        d.show()
        d.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            d.setMessage("Lese vom Steuergerät …")
            engine.request(r)
        }
        engine.request(r)
        return d
    }

    // ---------- More menu ----------

    private fun showMore() {
        val items = arrayOf(
            "Live-Werte (alles, was das Auto liefert)",
            "AU-/TÜV-Check (Prüfbereitschaft)",
            "Wartung",
            "0–100 km/h messen",
            "Statistik",
            "Fahrzeug-Check (Thermostat, Batterie, Lambdasonde)",
            "Tankstellen in der Nähe",
            "Diagnose-Protokoll",
            "Datensicherung",
            "OBD-Adapter wählen",
            "Aufzeichnungen (Diagramme und Karte)",
            "Adapter-Check (Klon? Wie schnell?)",
            "Kacheln anpassen",
            "Nach Updates suchen (installiert: ${Updater.localVersion(this)})",
        )
        AlertDialog.Builder(this)
            .setTitle("Mehr")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> showLiveValues()
                    1 -> showReadiness()
                    2 -> showMaintenance()
                    3 -> showAccel()
                    4 -> showStats()
                    5 -> showChecks()
                    6 -> showStations()
                    7 -> showDiag()
                    8 -> showBackup()
                    9 -> pickDevice()
                    10 -> showRecordings()
                    11 -> showAdapterCheck()
                    12 -> toast("Eine Kachel (z. B. Geschwindigkeit) lange drücken und auswählen, was sie zeigen soll.")
                    13 -> checkUpdate(manual = true)
                }
            }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun showLiveValues() {
        if (!needConnection()) return
        liveDialog = requestDialog("Live-Werte", Request.LIVE_VALUES, "Aktualisieren").also {
            it.setOnDismissListener { liveDialog = null }
        }
    }

    private fun showReadiness() {
        if (!needConnection()) return
        readinessDialog = requestDialog("AU-/TÜV-Check", Request.READINESS, "Neu prüfen").also {
            it.setOnDismissListener { readinessDialog = null }
        }
    }

    private fun showAccel() {
        if (!needConnection()) return
        val d = AlertDialog.Builder(this)
            .setTitle("0–100 km/h")
            .setMessage("Bitte anhalten …")
            .setPositiveButton("Beenden", null)
            .create()
        d.setOnDismissListener {
            accelDialog = null
            engine.cancelAccel()
        }
        d.show()
        accelDialog = d
        engine.startAccel()
    }

    private fun showDiag() {
        val lines = engine.diag.snapshot(300)
        val tv = monoText(if (lines.isEmpty()) "Noch keine Einträge." else lines.joinToString("\n"))
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Diagnose-Protokoll")
            .setView(scroll)
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Teilen") { _, _ ->
                val all = engine.diag.snapshot(3000)
                val version = try {
                    packageManager.getPackageInfo(packageName, 0).versionName
                } catch (e: Exception) {
                    "?"
                }
                val head = "OBD2 Board $version · Android ${Build.VERSION.RELEASE} · " +
                    "${Build.MANUFACTURER} ${Build.MODEL} · Profil ${PROFILES[engine.profileIndex].name}\n\n"
                share("OBD2 Board Diagnose-Protokoll", head + all.joinToString("\n"))
            }
            .setNegativeButton("Leeren") { _, _ -> engine.diag.clear() }
            .show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun askVehicle(fingerprint: String) {
        if (vehicleDialogShown || isFinishing) return
        vehicleDialogShown = true
        val names = PROFILES.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Welches Auto ist das?")
            .setItems(names) { _, i ->
                engine.assignVehicle(fingerprint, i)
                toast("Gemerkt – beim nächsten Mal wird ${PROFILES[i].name} automatisch gewählt")
            }
            .setNegativeButton("Später", null)
            .setOnDismissListener { vehicleDialogShown = false }
            .show()
    }

    // ---------- Recordings and adapter check ----------

    private fun showRecordings() {
        engine.recorder.flush()
        val files = engine.recorder.list()
        if (files.isEmpty()) {
            toast(
                if (engine.record) "Noch keine Aufzeichnung – jede Fahrt wird automatisch aufgezeichnet."
                else "Aufzeichnung ist in den Einstellungen ausgeschaltet.",
            )
            return
        }
        val inName = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.GERMANY)
        val outName = SimpleDateFormat("EE dd.MM.yyyy  HH:mm", Locale.GERMANY)
        val items = files.map { f ->
            val n = f.name.removePrefix("fahrt_").removeSuffix(".csv")
            val label = if (n == "demo") "Demo-Fahrt" else try {
                outName.format(inName.parse(n)!!)
            } catch (e: Exception) {
                n
            }
            "$label   (${f.length() / 1024} KB)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Aufzeichnungen")
            .setItems(items) { _, i ->
                startActivity(Intent(this, RecordingActivity::class.java).putExtra(RecordingActivity.EXTRA_FILE, files[i].absolutePath))
            }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun showAdapterCheck() {
        if (!needConnection()) return
        adapterDialog = requestDialog("Adapter-Check", Request.ADAPTER_CHECK, "Neu prüfen").also {
            it.setMessage("Prüfe Adapter … (ca. 10 Sekunden)")
            it.setOnDismissListener { adapterDialog = null }
        }
    }

    // ---------- Vehicle check ----------

    private fun showChecks() {
        val sb = StringBuilder()
        sb.append("THERMOSTAT\n")
        sb.append(engine.thermostatVerdict() ?: "Noch keine Messung – braucht einen Kaltstart (unter 40 °C) mit Fahrt bis 80 °C.")
        sb.append("\n\nBATTERIE UND LICHTMASCHINE\n")
        val batt = engine.batteryVerdicts()
        sb.append(
            if (batt.isEmpty()) "Noch keine Messung – App vor dem Anlassen verbinden (Zündung an, Motor aus)."
            else batt.joinToString("\n"),
        )
        sb.append("\n\nLAMBDASONDE\n")
        sb.append(engine.lambdaVerdict() ?: "Noch nicht getestet – „Lambda-Test“ antippen.")
        sb.append("\n\nKURZSTRECKEN\n")
        sb.append(ShortTrips.verdict(engine.store.load()) ?: "Noch zu wenige Fahrten mit Temperaturdaten (ab 5).")
        sb.append("\n\nHinweis: Die Prüfungen sind Hinweise aus den OBD-Werten, keine Werkstatt-Diagnose.")
        AlertDialog.Builder(this)
            .setTitle("Fahrzeug-Check – ${PROFILES[engine.profileIndex].name}")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString()).apply { typeface = Typeface.DEFAULT }) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Lambda-Test") { _, _ -> showLambdaTest() }
            .show()
    }

    private fun showLambdaTest() {
        if (!needConnection()) return
        AlertDialog.Builder(this)
            .setTitle("Lambda-Test")
            .setMessage(
                "Nur im Stand, Handbremse an, Motor warm (Kühlwasser über 80 °C).\n\n" +
                    "Nach „Start“ die Drehzahl 20 Sekunden lang um 2500 U/min halten. " +
                    "Die App misst, wie schnell die Sonde vor dem Kat zwischen mager und fett wechselt.",
            )
            .setPositiveButton("Start") { _, _ ->
                val coolant = engine.lastLive?.sample?.coolantC
                if (coolant != null && coolant < 75 && !engine.isDemo) {
                    toast("Motor noch kalt (${coolant.toInt()} °C) – erst warmfahren")
                    return@setPositiveButton
                }
                val d = AlertDialog.Builder(this)
                    .setTitle("Lambda-Test")
                    .setMessage("Starte …")
                    .setPositiveButton("Schließen", null)
                    .create()
                d.setOnDismissListener {
                    lambdaDialog = null
                    engine.cancelLambdaTest()
                }
                d.show()
                lambdaDialog = d
                engine.startLambdaTest()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Petrol stations ----------

    private fun showStations() {
        val list = engine.stations
        val fresh = System.currentTimeMillis() - engine.stationsTime < 30 * 60_000L
        if (list.isEmpty() || !fresh) {
            if (engine.apiKey.isBlank()) {
                toast("Dafür in den Einstellungen den kostenlosen Tankerkönig-Schlüssel eintragen")
                return
            }
            val d = AlertDialog.Builder(this)
                .setTitle("Tankstellen")
                .setMessage("Lade Preise …")
                .setNegativeButton("Abbrechen", null)
                .create()
            d.setOnDismissListener { stationsDialog = null }
            d.show()
            stationsDialog = d
            engine.refreshPrice()
            return
        }
        val time = SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(engine.stationsTime))
        val shown = list.take(15)
        val items = shown.map {
            String.format(
                Locale.GERMANY, "%.3f €   %s · %.1f km\n%s",
                it.price, it.brand.ifBlank { it.name }, it.distKm, it.address,
            )
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("E5 in der Nähe (Stand $time)")
            .setItems(items) { _, i ->
                try {
                    startActivity(engine.navigationIntent(shown[i]))
                } catch (e: Exception) {
                    toast("Keine Navigations-App gefunden")
                }
            }
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Aktualisieren") { _, _ ->
                engine.refreshPrice()
                toast("Lade Preise …")
            }
            .show()
    }

    // ---------- Backup ----------

    private fun showBackup() {
        AlertDialog.Builder(this)
            .setTitle("Datensicherung")
            .setMessage(
                "Sichert Einstellungen, Fahrtenbuch, Tank, Wartung und Spritpreise in eine Datei " +
                    "(z. B. auf einen USB-Stick oder in Google Drive).\n\n" +
                    "Beim Wiederherstellen werden die aktuellen Daten ersetzt.",
            )
            .setPositiveButton("Sichern") { _, _ ->
                val name = "obd2-board-" + SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY).format(Date()) + ".json"
                engine.saveState()
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json").putExtra(Intent.EXTRA_TITLE, name),
                    REQ_BACKUP_SAVE,
                )
            }
            .setNeutralButton("Wiederherstellen") { _, _ ->
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                    REQ_BACKUP_LOAD,
                )
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    @Deprecated("Activity result API of the framework")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            when (requestCode) {
                REQ_BACKUP_SAVE -> {
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(engine.exportBackup().toByteArray()) }
                    toast("Sicherung gespeichert")
                }
                REQ_BACKUP_LOAD -> {
                    val text = contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                    engine.importBackup(text)
                    AlertDialog.Builder(this)
                        .setTitle("Wiederhergestellt")
                        .setMessage("Die App wird jetzt beendet. Bitte danach neu öffnen.")
                        .setCancelable(false)
                        .setPositiveButton("OK") { _, _ ->
                            stopService(Intent(this, ObdService::class.java))
                            finishAffinity()
                            Runtime.getRuntime().exit(0)
                        }
                        .show()
                }
            }
        } catch (e: Exception) {
            toast("Fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---------- App update ----------

    /** At most once a day, when switched on in the settings. */
    private fun autoCheckUpdate() {
        if (!engine.prefs.getBoolean("autoUpdate", true)) return
        val today = PriceHistory.epochDay(System.currentTimeMillis())
        if (engine.prefs.getLong("updateCheckDay", -1) == today) return
        engine.prefs.edit().putLong("updateCheckDay", today).apply()
        checkUpdate(manual = false)
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) toast("Suche nach Updates …")
        Thread {
            val result = try {
                Result.success(Updater.check(this))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { info ->
                    when {
                        info != null -> offerUpdate(info)
                        manual -> toast("Du hast die neueste Version (${Updater.localVersion(this)})")
                    }
                }.onFailure { e ->
                    engine.diag.add("Update-Suche fehlgeschlagen: ${e.message}")
                    if (manual) toast("Update-Suche fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    private fun offerUpdate(info: UpdateInfo) {
        val notes = info.notes.replace("**", "").replace("## ", "").trim().take(1500)
        AlertDialog.Builder(this)
            .setTitle("Update auf ${info.version} verfügbar")
            .setMessage("Installiert: ${Updater.localVersion(this)}\n\n$notes")
            .setPositiveButton("Installieren") { _, _ -> installUpdate(info) }
            .setNegativeButton("Später", null)
            .show()
    }

    private fun installUpdate(info: UpdateInfo) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Einmal erlauben")
                .setMessage(
                    "Damit sich die App selbst aktualisieren kann, im nächsten Fenster " +
                        "„Dieser Quelle vertrauen“ / „Von dieser Quelle zulassen“ einschalten, " +
                        "dann zurück und noch einmal „Installieren“ tippen.",
                )
                .setPositiveButton("Weiter") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Abbrechen", null)
                .show()
            return
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Update ${info.version}")
            .setMessage("Lade herunter …")
            .setCancelable(false)
            .create()
        d.show()
        engine.saveState()
        Thread {
            try {
                Updater.install(this, info) { pct -> runOnUiThread { d.setMessage("Lade herunter … $pct %") } }
                runOnUiThread {
                    d.setMessage("Android fragt gleich, ob das Update installiert werden soll – „Installieren“ tippen.")
                    root.postDelayed({ if (d.isShowing) d.dismiss() }, 4000)
                }
            } catch (e: Exception) {
                engine.diag.add("Update-Download fehlgeschlagen: ${e.message}")
                runOnUiThread {
                    d.dismiss()
                    toast("Update fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    // ---------- Maintenance ----------

    private fun showMaintenance() {
        val m = engine.maintenance()
        val odo = engine.odometer()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        box.addView(TextView(this).apply {
            text = "Kilometerstand jetzt (vom Tacho, danach zählt die App selbst weiter):"
            setPadding(0, dp(8), 0, 0)
        })
        val odoField = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(if (engine.hasOdometer()) odo.toLong().toString() else "")
            hint = "z. B. 187500"
        }
        box.addView(odoField)
        val rows = m.items.map { item ->
            box.addView(TextView(this).apply {
                val rest = if (engine.hasOdometer()) m.remainingKm(item, odo) else null
                text = "${item.name} – alle ${item.intervalKm} km\n" + when {
                    rest == null -> "noch nicht erfasst"
                    rest < 0 -> "überfällig seit ${(-rest).toInt()} km"
                    else -> "fällig in ${rest.toInt()} km"
                }
                setPadding(0, dp(14), 0, 0)
            })
            val done = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = "zuletzt bei km"
                setText(item.lastDoneKm?.toLong()?.toString() ?: "")
            }
            val interval = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = "Intervall km"
                setText(item.intervalKm.toString())
            }
            val doneNow = Button(this).apply {
                text = "Heute erledigt"
                isAllCaps = false
                setOnClickListener {
                    val now = odoField.text.toString().toDoubleOrNull()
                    if (now == null) toast("Erst den Kilometerstand eintragen") else done.setText(now.toLong().toString())
                }
            }
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(done, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(interval, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(doneNow)
            })
            Triple(item, done, interval)
        }
        box.addView(TextView(this).apply {
            text = "Intervalle bitte mit dem Serviceheft abgleichen (vor allem den Zahnriemen)."
            setTextColor(Theme.MUTED)
            setPadding(0, dp(12), 0, dp(8))
        })
        AlertDialog.Builder(this)
            .setTitle("Wartung – ${PROFILES[engine.profileIndex].name}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Speichern") { _, _ ->
                odoField.text.toString().toDoubleOrNull()?.let { engine.setOdometer(it) }
                rows.forEach { (item, done, interval) ->
                    item.lastDoneKm = done.text.toString().toDoubleOrNull()
                    interval.text.toString().toIntOrNull()?.takeIf { it in 1000..300000 }?.let { item.intervalKm = it }
                }
                engine.saveMaintenance(m)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Statistics ----------

    private fun showStats() {
        val records = engine.store.load()
        val months = MonthlyStats.last(records, System.currentTimeMillis())
        val chart = BarChart(this).apply { bars = months.map { it.label to it.avgPer100 } }
        val sb = StringBuilder("Monat      km    Liter    Kosten\n")
        months.forEach {
            sb.append(String.format(Locale.GERMANY, "%-6s %6.0f %8.1f %8.2f €\n", it.label, it.km, it.liters, it.cost))
        }
        val ranking = engine.hourly.ranking()
        sb.append("\nGünstigste Tankzeit (aus den Preisabrufen der App):\n")
        if (ranking.size < 3) {
            sb.append("Noch zu wenige Daten (${engine.hourly.samples()} Abrufe) – kommt mit der Zeit.\n")
        } else {
            ranking.take(3).forEach { (h, p) ->
                sb.append(String.format(Locale.GERMANY, "  %02d–%02d Uhr  Ø %.3f €\n", h, (h + 1) % 24, p))
            }
            val (hi, hp) = ranking.last()
            sb.append(String.format(Locale.GERMANY, "Teuerste Zeit: %02d–%02d Uhr  Ø %.3f €\n", hi, (hi + 1) % 24, hp))
        }
        engine.bestAccel()?.let { sb.append("\nBestwert 0–100 km/h: ${fmt(it)} s\n") }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "Ø Verbrauch pro Monat (l/100 km)"
                setPadding(dp(24), dp(8), dp(24), 0)
            })
            addView(chart, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)).apply {
                setMargins(dp(16), dp(8), dp(16), 0)
            })
            addView(monoText(sb.toString().trimEnd()))
        }
        AlertDialog.Builder(this)
            .setTitle("Statistik")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Schließen", null)
            .show()
    }

    // ---------- Fault codes ----------

    private fun showDtc() {
        if (!needConnection()) return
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
            engine.request(Request.READ_DTC)
        }
        dtcDialog = d
        engine.request(Request.READ_DTC)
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
                engine.request(Request.CLEAR_DTC)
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
            r.freeze?.let { f ->
                sb.append("\nFreeze Frame – so lief der Motor, als ${f.dtc ?: "der Fehler"} gespeichert wurde:\n")
                if (f.values.isEmpty()) sb.append("(keine Werte gespeichert)\n")
                f.values.forEach { sb.append("  ${it.name}: ${it.value}\n") }
            }
        }
        d.setMessage(sb.toString().trimEnd())
    }

    // ---------- Logbook ----------

    private fun showLogbook() {
        val records = engine.store.load()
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
            val car = PROFILES.getOrNull(r.vehicle)?.let { "  " + it.name.split(' ').take(2).joinToString(" ") } ?: ""
            sb.append(
                "${df.format(Date(r.startMs))}  ${fmt(r.km)} km  ${r.durationS / 60} min  " +
                    "Ø ${r.avgPer100?.let { fmt(it) } ?: "–"}  ${fmt(r.cost, 2)} €" +
                    (if (r.eco >= 0) "  Eco ${r.eco}" else "") + "$car\n",
            )
        }
        AlertDialog.Builder(this)
            .setTitle("Fahrtenbuch")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString())) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Als CSV teilen") { _, _ -> share("Fahrtenbuch OBD2 Board", engine.store.csv()) }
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
                val appLiters = engine.tank.usedL
                val suggestion = engine.refuel(liters)
                if (suggestion != null && kotlin.math.abs(suggestion - engine.calc.calibration) >= 0.01) {
                    AlertDialog.Builder(this)
                        .setTitle("Korrekturfaktor anpassen?")
                        .setMessage(
                            "Getankt: ${fmt(liters, 2)} l, die App hat ${fmt(appLiters, 2)} l berechnet.\n\n" +
                                "Faktor von ${fmt(engine.calc.calibration, 2)} auf ${fmt(suggestion, 2)} ändern?",
                        )
                        .setPositiveButton("Übernehmen") { _, _ -> engine.setCalibration(suggestion) }
                        .setNegativeButton("Nein", null)
                        .show()
                } else {
                    toast("Tank voll – die Reichweite wird ab jetzt berechnet")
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
        fun check(t: String, on: Boolean) = CheckBox(this).apply {
            text = t
            isChecked = on
            box.addView(this)
        }

        label("Fahrzeug (wird nach der ersten Zuordnung automatisch erkannt)")
        val group = RadioGroup(this)
        PROFILES.forEachIndexed { i, p ->
            group.addView(RadioButton(this).apply {
                id = 1000 + i
                text = p.name
            })
        }
        group.check(1000 + engine.profileIndex)
        box.addView(group)

        label("Hintergrund")
        val autostart = check("Beim Einschalten der OttoScreen automatisch verbinden", engine.autostart)
        val openOnBoot = check("Dabei auch die App öffnen (braucht „Über anderen Apps einblenden“)", engine.openOnBoot)
        val overlay = check("Schwebende Verbrauchsanzeige über CarPlay", engine.overlay)
        val voice = check("Sprachansagen für Warnungen", engine.voice)
        val record = check("Fahrten aufzeichnen (Diagramme, Karte per GPS)", engine.record)
        val autoUpdate = check("Täglich nach App-Updates suchen", engine.prefs.getBoolean("autoUpdate", true))

        label("Spritpreis")
        val auto = check("Automatisch (E5, Ø 7 Tage, Tankstellen im Umkreis von 10 km)", engine.autoPrice)
        label("Tankerkönig-API-Schlüssel (kostenlos auf creativecommons.tankerkoenig.de)")
        val key = EditText(this).apply {
            setText(engine.apiKey)
            setSingleLine(true)
            box.addView(this)
        }
        label("Preisalarm: Benachrichtigung, wenn E5 in der Nähe höchstens so viel kostet (€/l, leer = aus)")
        val alarm = number(if (engine.alarmPrice > 0) String.format(Locale.US, "%.3f", engine.alarmPrice) else "")
        label("Spritpreis manuell / Ersatz (€/l)")
        val price = number(String.format(Locale.US, "%.3f", engine.manualPrice))
        label("Tankgröße (l)")
        val tankSize = number(String.format(Locale.US, "%.0f", engine.tank.tankSizeL))
        label("Korrekturfaktor Verbrauch")
        val cal = number(String.format(Locale.US, "%.2f", engine.calc.calibration))

        AlertDialog.Builder(this)
            .setTitle("Einstellungen")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Speichern") { _, _ ->
                fun num(e: EditText) = e.text.toString().replace(',', '.').toDoubleOrNull()
                engine.autoPrice = auto.isChecked
                engine.apiKey = key.text.toString().trim()
                engine.autostart = autostart.isChecked
                engine.openOnBoot = openOnBoot.isChecked
                engine.overlay = overlay.isChecked
                val voiceNew = voice.isChecked && !engine.voice
                engine.voice = voice.isChecked
                engine.record = record.isChecked
                engine.prefs.edit().putBoolean("autoUpdate", autoUpdate.isChecked).apply()
                engine.alarmPrice = num(alarm)?.takeIf { it in 0.5..5.0 } ?: 0.0
                num(price)?.takeIf { it in 0.5..5.0 }?.let { engine.manualPrice = it }
                num(tankSize)?.takeIf { it in 20.0..150.0 }?.let { engine.tank.tankSizeL = it }
                num(cal)?.takeIf { it in 0.5..1.5 }?.let { engine.calc.calibration = it }
                engine.setProfile(group.checkedRadioButtonId - 1000) // also saves all settings
                engine.refreshPrice()
                if (voiceNew) engine.testVoice()
                val needOverlay = engine.overlay || engine.openOnBoot
                if (needOverlay && !Settings.canDrawOverlays(this)) {
                    toast("Bitte „Über anderen Apps einblenden“ für OBD2 Board erlauben")
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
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

    private fun card(padH: Int = 16, padV: Int = 12, radius: Int = 16) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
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
        val demo = engine.isDemo
        val label = if (demo) "Demo aus" else "Demo"
        val res = if (demo) R.drawable.ic_stop else R.drawable.ic_play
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
    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun createViews() {
        statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Theme.AMBER)
            }
        }
        status = text(15f, Color.rgb(180, 186, 198)).apply {
            text = "Starte …"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        profileText = text(15f, Color.rgb(180, 186, 198))
        priceText = text(14f, Theme.TEXT).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Theme.CARD)
                setStroke(dp(1), Theme.BORDER)
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        bigValue = text(96f, Theme.TEXT, num = true).apply { text = "–" }
        bigUnit = text(24f, Theme.MUTED).apply { text = "l/100 km" }
        segments = SegmentBar(this)
        scaleMax = text(12f, Color.rgb(107, 114, 128), num = true).apply { text = "20" }
        graph = GraphView(this, engine.graphData)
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
        for (i in 0 until 4) {
            slotValue[i] = text(26f, num = true).apply { text = "–" }
            slotCaption[i] = caption("", 11f)
            slotUnit[i] = text(14f, Theme.MUTED).apply { setPadding(0, 0, 0, dp(2)) }
        }
        applyTileLabels()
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

    private fun tile(slot: Int) = card(padH = 14, padV = 8, radius = 14).apply {
        addView(slotCaption[slot]!!.detached())
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(slotValue[slot]!!.detached())
            addView(slotUnit[slot]!!.detached())
        }, lp(wrap, wrap).apply { topMargin = dp(4) })
        isLongClickable = true
        setOnLongClickListener {
            chooseTile(slot)
            true
        }
    }

    private fun applyTileLabels() {
        for (i in 0 until 4) {
            val k = TileKind.of(engine.tiles[i])
            slotCaption[i]?.text = k.label.uppercase(Locale.GERMANY)
            slotUnit[i]?.text = if (k.unit.isEmpty()) "" else " ${k.unit}"
        }
    }

    private fun chooseTile(slot: Int) {
        val kinds = TileKind.values()
        AlertDialog.Builder(this)
            .setTitle("Kachel ${slot + 1} zeigt …")
            .setSingleChoiceItems(kinds.map { it.label }.toTypedArray(), kinds.indexOf(TileKind.of(engine.tiles[slot]))) { d, i ->
                engine.tiles = engine.tiles.toMutableList().also { it[slot] = kinds[i].name }
                engine.saveSettings()
                applyTileLabels()
                engine.lastLive?.let { render(it) }
                d.dismiss()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /** Text and colour of a tile value. */
    private fun tileValue(k: TileKind, st: LiveState): Pair<String, Int> {
        val s = st.sample
        fun num(v: Double?, digits: Int = 0) = v?.let { if (digits == 0) "${it.toInt()}" else fmt(it, digits) } ?: "–"
        return when (k) {
            TileKind.SPEED -> num(s.speedKmh) to Theme.TEXT
            TileKind.RPM -> num(s.rpm) to Theme.TEXT
            TileKind.GEAR -> (st.gear?.toString() ?: if ((s.speedKmh ?: 0.0) < 5) "–" else "N") to Theme.TEXT
            TileKind.COOLANT -> {
                val c = s.coolantC
                num(c) to when {
                    c == null -> Theme.MUTED
                    c >= 105 -> Theme.RED
                    c < 70 -> Theme.AMBER
                    else -> Theme.TEXT
                }
            }
            TileKind.VOLTAGE -> {
                val v = s.voltage
                num(v, 1) to when {
                    v == null -> Theme.MUTED
                    (s.rpm ?: 0.0) > 500 && v < 13.0 -> Theme.RED
                    else -> Theme.TEXT
                }
            }
            TileKind.IAT -> num(s.iatC) to Theme.TEXT
            TileKind.MAP -> num(s.mapKpa) to Theme.TEXT
            TileKind.THROTTLE -> num(s.throttlePct) to Theme.TEXT
            TileKind.TRIM -> {
                val t = if (s.stftPct == null && s.ltftPct == null) null else (s.stftPct ?: 0.0) + (s.ltftPct ?: 0.0)
                (t?.let { (if (it > 0) "+" else "") + fmt(it) } ?: "–") to
                    if (t != null && kotlin.math.abs(t) > 12) Theme.AMBER else Theme.TEXT
            }
            TileKind.LPH -> num(engine.calc.litersPerHour(s), 1) to Theme.TEXT
            TileKind.TRIP_TIME -> {
                val t = engine.trip
                (if (t.active) "${(System.currentTimeMillis() - t.startMs) / 60000}" else "–") to Theme.TEXT
            }
        }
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
        addView(bigUnit.detached(), lp(wrap, wrap).apply {
            leftMargin = dp(14)
            bottomMargin = dp(10)
        })
    }

    private fun tripCard(withAvgColumn: Boolean) = card().apply {
        if (!withAvgColumn) {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(caption("Diese Fahrt"), lp(0, wrap, 1f))
                addView(valueWithUnit(tripAvg, "l/100 km Ø", 15f))
            })
        } else {
            addView(caption("Diese Fahrt"))
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            if (withAvgColumn) addView(stat(tripAvg, "Ø l/100 km"), lp(0, wrap, 1f))
            addView(stat(tripKm, "km"), lp(0, wrap, 1f))
            if (!withAvgColumn) addView(stat(tripL, "Liter"), lp(0, wrap, 1f))
            addView(stat(tripCost, "Kosten"), lp(0, wrap, 1f))
        }, lp(match, wrap).apply { topMargin = dp(6) })
    }

    private fun navRow(iconOnly: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val gap = dp(if (iconOnly) 6 else 10)
        fun add(v: View, fixedDp: Int = 0) {
            val p = if (fixedDp > 0) lp(dp(fixedDp), dp(48)) else lp(0, dp(48), 1f)
            if (childCount > 0) p.leftMargin = gap
            addView(v, p)
        }
        add(navButton(R.drawable.ic_engine, "Fehler", iconOnly) { showDtc() })
        add(navButton(R.drawable.ic_list, "Fahrten", iconOnly) { showLogbook() })
        add(navButton(R.drawable.ic_fuel, "Tanken", iconOnly) { showRefuel() })
        add(navButton(R.drawable.ic_more, "Mehr", iconOnly) { showMore() })
        val demo = navButton(R.drawable.ic_play, "Demo", iconOnly) {
            if (engine.isDemo) {
                engine.stopSource()
                connect()
            } else {
                engine.startDemo()
            }
            updateDemoButton()
        }
        demoButton = demo
        add(demo)
        val settings = navButton(R.drawable.ic_settings, "Einstellungen", true) { showSettings() }
        if (iconOnly) add(settings) else add(settings, fixedDp = 64)
    }

    private fun buildWide(): View {
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot.detached(), lp(dp(10), dp(10)).apply { rightMargin = dp(10) })
            addView(status.detached(), lp(0, wrap, 1f))
            addView(profileText.detached(), lp(wrap, wrap).apply { rightMargin = dp(10) })
            addView(priceText.detached())
        }

        val hero = card(padH = 20, padV = 16).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(caption("Momentanverbrauch"), lp(0, wrap, 1f))
                addView(warnText.detached(), lp(wrap, wrap).apply { leftMargin = dp(12) })
            }, lp(match, dp(28)))
            addView(bigRow(), lp(match, wrap).apply { topMargin = dp(2) })
            addView(segments.detached(), lp(match, dp(14)).apply { topMargin = dp(6) })
            addView(scaleRow(), lp(match, wrap).apply { topMargin = dp(3) })
            addView(graph.detached(), lp(match, 0, 1f).apply { topMargin = dp(8) })
            addView(tipText.detached(), lp(match, dp(26)).apply { topMargin = dp(4) })
        }

        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fun row(a: View, b: View) = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(a, lp(0, wrap, 1f))
                addView(b, lp(0, wrap, 1f).apply { leftMargin = dp(10) })
            }
            addView(row(tile(0), tile(1)))
            addView(
                row(tile(2), tile(3)),
                lp(match, wrap).apply { topMargin = dp(10) },
            )
        }

        val range = card(padV = 10).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(caption("Reichweite"), lp(0, wrap, 1f))
                addView(rangeText.detached())
                addView(rangeSub.detached(), lp(wrap, wrap).apply { bottomMargin = dp(2) })
            })
            addView(fuelBar.detached(), lp(match, dp(8)).apply { topMargin = dp(8) })
        }

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tripCard(withAvgColumn = false))
            addView(tiles, lp(match, wrap).apply { topMargin = dp(10) })
            addView(range, lp(match, wrap).apply { topMargin = dp(10) })
        }

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(hero, lp(0, match, 1.55f))
            addView(right, lp(0, match, 1f).apply { leftMargin = dp(16) })
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(top, lp(match, dp(28)))
            addView(main, lp(match, 0, 1f).apply { topMargin = dp(10) })
            addView(navRow(iconOnly = false), lp(match, wrap).apply { topMargin = dp(10) })
        }
    }

    private fun buildCompact(): View {
        val hero = card(padH = 16, padV = 12).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(statusDot.detached(), lp(dp(8), dp(8)).apply { rightMargin = dp(8) })
                addView(status.detached(), lp(0, wrap, 1f))
            })
            addView(warnText.detached(), lp(wrap, wrap).apply { topMargin = dp(8) })
            addView(bigRow(), lp(match, wrap).apply { topMargin = dp(6) })
            addView(segments.detached(), lp(match, dp(12)).apply { topMargin = dp(6) })
            addView(tipText.detached(), lp(match, dp(26)).apply { topMargin = dp(6) })
        }

        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tile(2), lp(0, wrap, 1f))
            addView(tile(3), lp(0, wrap, 1f).apply { leftMargin = dp(8) })
        }

        // Content scrolls if the window is low; the buttons stay at the bottom.
        // Graph, range, speed and rpm are not shown here; they keep updating detached.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hero)
            addView(tripCard(withAvgColumn = true), lp(match, wrap).apply { topMargin = dp(8) })
            addView(tiles, lp(match, wrap).apply { topMargin = dp(8) })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(ScrollView(this@MainActivity).apply {
                isVerticalScrollBarEnabled = false
                addView(content)
            }, lp(match, 0, 1f))
            addView(navRow(iconOnly = true), lp(match, wrap).apply { topMargin = dp(8) })
        }
    }
}
