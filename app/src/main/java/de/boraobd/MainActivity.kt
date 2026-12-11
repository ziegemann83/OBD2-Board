package de.boraobd

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.ContentValues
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
import android.provider.MediaStore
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
    ECO("Spar-Trainer", "%"),
    GHOST("Gegner (beste Fahrt)", "l"),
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
        private const val REQ_BACKUP_TREE = 4
        private const val REQ_SCAN = 5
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
    private var perfDialog: AlertDialog? = null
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
    private lateinit var shiftView: ShiftLightView
    private lateinit var ecoBar: EcoTrainerBar
    private lateinit var coachText: TextView
    private var nightOverlay: View? = null
    private var nightApplied: Boolean? = null

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Full colour depth, so gradients do not show steps (banding)
        window.setFormat(android.graphics.PixelFormat.RGBA_8888)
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
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra("showSummary", false) == true) {
            i.removeExtra("showSummary")
            root.post { engine.lastSummary?.let { showSummary(it) } }
        }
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
        // Trip cut off by the OttoScreen losing power: show it now
        engine.takeRestoredSummary()?.let { s -> root.post { showSummary(s) } }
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
        if (!inPip) applyLayout(newConfig.screenWidthDp)
    }

    // ---------- Mini window (picture-in-picture, needs no special permission) ----------

    private var inPip = false

    private fun pipSupported() =
        Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun enterMiniWindow(quiet: Boolean = false) {
        if (!pipSupported()) {
            if (!quiet) toast("Dieses Gerät unterstützt kein Mini-Fenster (Bild-in-Bild)")
            return
        }
        try {
            enterPictureInPictureMode(
                android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build(),
            )
        } catch (e: Exception) {
            if (!quiet) toast("Mini-Fenster nicht möglich: ${e.message}")
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (engine.prefs.getBoolean("autoPip", false)) enterMiniWindow(quiet = true)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        compact = null
        if (inPip) {
            bigValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            bigUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            root.removeAllViews()
            root.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                addView(bigValue.detached())
                addView(bigUnit.detached())
                addView(warnText.detached().apply { maxLines = 1 })
            }, FrameLayout.LayoutParams(match, match))
        } else {
            warnText.maxLines = 2
            applyLayout(resources.configuration.screenWidthDp)
        }
    }

    /** Opens the "display over other apps" page; falls back to the general list or the app info. */
    private fun openOverlaySettings() {
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
        toast("Diese Einstellung gibt es auf diesem Gerät nicht – stattdessen das Mini-Fenster nutzen (Mehr)")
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
        if (requestCode == REQ_SCAN) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) scanAll()
            else toast("Ohne Berechtigung „Geräte in der Nähe“ kann die App keine BLE-Adapter suchen")
            return
        }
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
        if (engine.start() == Engine.StartResult.NO_DEVICE) startSetup()
    }

    private fun pickDevice() {
        val labels = arrayOf(
            "Adapter suchen (Bluetooth und Bluetooth LE) – empfohlen",
            "Aus gekoppelten Geräten wählen",
            "WLAN-Adapter",
        )
        AlertDialog.Builder(this)
            .setTitle("OBD-Adapter (jetzt: ${engine.adapterType.label})")
            .setItems(labels) { _, i ->
                when (i) {
                    0 -> scanAll()
                    1 -> pickClassic()
                    2 -> pickWifi()
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /**
     * Searches classic Bluetooth and BLE devices itself, so the adapter does not have
     * to be paired in the system settings (some head units only pair phones there).
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun scanAll() {
        val perms = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }.filter { !granted(it) }
        if (perms.isNotEmpty()) {
            requestPermissions(perms.toTypedArray(), REQ_SCAN)
            return
        }
        val bt = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (bt == null || !bt.isEnabled) {
            toast("Bluetooth ist aus – in den Einstellungen einschalten")
            return
        }
        data class Found(val address: String, val name: String, val ble: Boolean, val bonded: Boolean)
        val found = ArrayList<Found>()
        val list = android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList())
        fun add(f: Found) {
            if (found.any { it.address == f.address }) return
            found.add(f)
            val kind = when {
                f.ble -> "Bluetooth LE"
                f.bonded -> "gekoppelt"
                else -> "Bluetooth"
            }
            list.add("${f.name}   · $kind\n${f.address}")
        }
        try {
            bt.bondedDevices?.forEach { d ->
                val n = try { d.name } catch (e: SecurityException) { null }
                add(Found(d.address, n ?: "Unbekannt", d.type == android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE, true))
            }
        } catch (_: SecurityException) {
        }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: Intent) {
                if (i.action != android.bluetooth.BluetoothDevice.ACTION_FOUND) return
                val d: android.bluetooth.BluetoothDevice = (
                    if (Build.VERSION.SDK_INT >= 33) {
                        i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    }
                    ) ?: return
                val n = i.getStringExtra(android.bluetooth.BluetoothDevice.EXTRA_NAME)
                    ?: try { d.name } catch (e: SecurityException) { null }
                add(Found(d.address, n ?: "Entferntes Gerät (ohne Namen)", d.type == android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE, false))
            }
        }
        val filter = android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_FOUND)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_EXPORTED) else registerReceiver(receiver, filter)
        val ble = BleScan(bt) { dev, name -> runOnUiThread { add(Found(dev.address, name, true, false)) } }
        var stopped = false
        fun stopAll() {
            if (stopped) return
            stopped = true
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            try {
                bt.cancelDiscovery()
            } catch (_: SecurityException) {
            }
            ble.stop()
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Suche … (Zündung an, Adapter-Licht an)")
            .setAdapter(list) { _, i ->
                stopAll()
                val f = found[i]
                engine.setAdapter(f.address, if (f.ble) AdapterType.BLE else AdapterType.CLASSIC)
                ObdService.start(this)
                toast(
                    if (f.ble) "Verbinde per Bluetooth LE …"
                    else "Verbinde … Fragt Android nach einer PIN: 1234 eingeben (sonst 0000 oder 6789).",
                )
            }
            .setNegativeButton("Abbrechen", null)
            .create()
        d.setOnDismissListener { stopAll() }
        d.show()
        try {
            bt.startDiscovery()
        } catch (e: SecurityException) {
            toast("Suche nicht erlaubt: ${e.message}")
        }
        ble.start()
        root.postDelayed({
            if (!stopped && d.isShowing) {
                d.setTitle(
                    if (found.isEmpty()) "Nichts gefunden – Zündung an? Adapter neu einstecken"
                    else "Adapter wählen (Tipp: „OBDII“, „V-LINK“ oder ohne Namen)",
                )
            }
        }, 15000)
    }

    private fun pickWifi() {
        val field = EditText(this).apply {
            setText(engine.wifiHost)
            setSingleLine(true)
            hint = WifiLink.DEFAULT
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Erst die OttoScreen mit dem WLAN des Adapters verbinden (meist „WiFi_OBDII“ oder „V-LINK“). " +
                    "Adresse und Port stehen in der Anleitung, meist 192.168.0.10:35000."
            })
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("WLAN-Adapter")
            .setView(box)
            .setPositiveButton("Verbinden") { _, _ ->
                engine.setWifiAdapter(field.text.toString())
                ObdService.start(this)
            }
            .setNeutralButton("WLAN-Einstellungen") { _, _ -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun pickClassic() {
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
            toast("Kein gekoppeltes Gerät – die App sucht selbst")
            scanAll()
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
        val sum = engine.lastSummary
        if (sum != null && sum.record.startMs == r.startMs && r.km >= 0.3 && !engine.isDemo) {
            showSummary(sum)
            updateTrip()
            return
        }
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
        shiftView.visibility = if (engine.shiftLight) View.VISIBLE else View.GONE
        applyNight()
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

    override fun onPerf(run: PerfRun) {
        val d = perfDialog ?: return
        d.setMessage(perfText(run))
    }

    private fun perfText(run: PerfRun): String {
        if (run.state != PerfRun.State.DONE) return run.hint()
        val sb = StringBuilder()
        sb.append("${run.mode.label}: ${run.resultS?.let { fmt(it) } ?: "–"} s\n")
        if (run.mode == PerfMode.QUARTER) run.trapKmh?.let { sb.append("Endgeschwindigkeit: ${it.toInt()} km/h\n") }
        run.maxPowerPs?.let { sb.append("Leistung am Rad ca. ${it.toInt()} PS (grobe Schätzung)\n") }
        sb.append("Bestwert: ${engine.bestPerf(run.mode)?.let { fmt(it) } ?: "–"} s\n\n")
        sb.append("Genauigkeit etwa ±0,3 s (die K-Leitung liefert nur wenige Messpunkte pro Sekunde).")
        return sb.toString()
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
        if (engine.shiftLight) shiftView.set(st.shiftLeds, st.shiftFlash)
        ecoBar.ratio = st.ecoRatio
        val coach = ArrayList<String>()
        st.ecoRatio?.let { r ->
            val pct = kotlin.math.round((r - 1) * 100).toInt()
            coach += when {
                kotlin.math.abs(pct) < 3 -> "wie sonst"
                pct < 0 -> "${-pct} % sparsamer als sonst"
                else -> "$pct % mehr als sonst"
            }
        }
        st.ghostDeltaL?.let { g -> coach += "Gegner " + (if (g <= 0) "−" else "+") + fmt(kotlin.math.abs(g), 2) + " l" }
        coachText.text = if (coach.isEmpty()) "Spar-Trainer lernt noch …" else coach.joinToString(" · ")
        coachText.setTextColor(
            when {
                st.ecoRatio == null -> Theme.MUTED
                st.ecoRatio < 0.97 -> Theme.GREEN
                st.ecoRatio > 1.15 -> Theme.RED
                else -> Theme.TEXT
            },
        )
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
            rangeSub.text = " · ${fmt(rest, 0)} l" + if (engine.tank.exact) " im Tank" else " (geschätzt)"
            fuelBar.fraction = rest / engine.tank.tankSizeL
        } else {
            rangeText.text = "–"
            rangeSub.text = " „Tanken“ tippen"
            fuelBar.fraction = 0.0
        }
        fuelBar.invalidate()
        applyNight()
    }

    /** Night mode: darker screen and window brightness, by sun position or setting. */
    private fun applyNight() {
        val night = engine.isNight()
        if (nightApplied == night) return
        nightApplied = night
        nightOverlay?.visibility = if (night) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (night) 0.12f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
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
        val groups = listOf<Pair<String, List<Pair<String, () -> Unit>>>>(
            "Auto und Diagnose" to listOf(
                "Live-Werte (alles, was das Auto liefert)" to { showLiveValues() },
                "AU-/TÜV-Check (Prüfbereitschaft)" to { showReadiness() },
                "Ursachen-Diagnose (Gemisch, Temperaturgeber, Fehler)" to { showCauses() },
                "Fahrzeug-Check (Lüfter, Aussetzer, Tacho, Winterstart, Batterie …)" to { showChecks() },
                "Motorgesundheit über Zeit" to { showHealth() },
                "Fehler-Historie" to { showDtcHistory() },
                "Wartung, Ölwechsel und HU" to { showMaintenance() },
                "Teil getauscht (Messwerte neu lernen)" to { showPartReplaced() },
            ),
            "Fahrten und Auswertung" to listOf(
                "Statistik und Budget" to { showStats() },
                "Meine Strecken" to { showRoutes() },
                "Verbrauchs-Karte (wo du viel verbrauchst)" to { showHeatmap() },
                "Aufzeichnungen (Diagramme und Karte)" to { showRecordings() },
                "Fahrtenbuch fürs Finanzamt (Export)" to { showTaxLog() },
                "Erfolge" to { showAchievements() },
            ),
            "Tanken" to listOf(
                "Tankstellen in der Nähe" to { showStations() },
                "Vollgetankt eintragen" to { showRefuel() },
            ),
            "Anzeige und Extras" to listOfNotNull(
                if (pipSupported()) "Mini-Fenster (schwebend, z. B. über CarPlay)" to { enterMiniWindow() } else null,
                "Leistungsmessung (0–100, 80–120, Viertelmeile)" to { showPerf() },
                "Kacheln anpassen" to {
                    toast("Eine Kachel (z. B. Geschwindigkeit) lange drücken und auswählen, was sie zeigen soll.")
                },
            ),
            "Adapter und System" to listOf(
                "OBD-Adapter wählen (Bluetooth, WLAN, BLE)" to { pickDevice() },
                "Adapter-Check (Klon? Wie schnell?)" to { showAdapterCheck() },
                "Diagnose-Protokoll" to { showDiag() },
                "Datensicherung" to { showBackup() },
                "Speicherplatz" to { showStorage() },
                "Einrichtung erneut durchgehen" to { startSetup(force = true) },
                "Nach Updates suchen (installiert: ${Updater.localVersion(this)})" to { checkUpdate(manual = true) },
            ),
        )
        AlertDialog.Builder(this)
            .setTitle("Mehr")
            .setItems(groups.map { "${it.first}  ›" }.toTypedArray()) { _, g ->
                val items = groups[g].second
                AlertDialog.Builder(this)
                    .setTitle(groups[g].first)
                    .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
                    .setNegativeButton("Zurück") { _, _ -> showMore() }
                    .show()
            }
            .setNegativeButton("Schließen", null)
            .show()
    }

    // ---------- First start: setup step by step ----------

    private fun startSetup(force: Boolean = false) {
        if (!force && engine.prefs.getBoolean("setupDone", false)) {
            pickDevice()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Willkommen bei OBD2 Board")
            .setMessage(
                "Einmal kurz einrichten (1 Minute):\n\n" +
                    "1. Fahrzeug\n2. Kilometerstand und HU\n3. Spritpreise (optional)\n4. OBD-Adapter\n\n" +
                    "Alles lässt sich später unter ⚙ und „Mehr“ ändern.",
            )
            .setPositiveButton("Los") { _, _ -> setupVehicle() }
            .setNegativeButton("Überspringen") { _, _ -> finishSetup() }
            .setCancelable(false)
            .show()
    }

    private fun setupVehicle() {
        var chosen = engine.profileIndex
        AlertDialog.Builder(this)
            .setTitle("1/4 · Welches Auto?")
            .setSingleChoiceItems(PROFILES.map { it.name }.toTypedArray(), chosen) { _, i -> chosen = i }
            .setPositiveButton("Weiter") { _, _ ->
                engine.setProfile(chosen)
                setupOdometer()
            }
            .setCancelable(false)
            .show()
    }

    private fun setupOdometer() {
        val odo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Kilometerstand, z. B. 187500"
            if (engine.hasOdometer()) setText(engine.odometer().toLong().toString())
        }
        val hu = EditText(this).apply {
            hint = "HU fällig, z. B. 05/2027"
            setText(engine.huText())
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Für Wartung, Ölwechsel und das Fahrtenbuch. Danach zählt die App selbst weiter. Beides kann leer bleiben."
            })
            addView(odo)
            addView(hu)
        }
        AlertDialog.Builder(this)
            .setTitle("2/4 · Kilometerstand und HU")
            .setView(box)
            .setPositiveButton("Weiter") { _, _ ->
                odo.text.toString().toDoubleOrNull()?.let { engine.setOdometer(it) }
                hu.text.toString().takeIf { Hu.parse(it) != null }?.let { engine.setHu(it) }
                setupPrice()
            }
            .setCancelable(false)
            .show()
    }

    private fun setupPrice() {
        val key = EditText(this).apply {
            hint = "Tankerkönig-API-Schlüssel"
            setText(engine.apiKey)
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Mit einem kostenlosen Schlüssel von Tankerkönig holt die App die E5-Preise in der Nähe " +
                    "(Durchschnitt, günstigste Tankstelle, Preisalarm, Tank-Assistent). Ohne Schlüssel gilt ein fester Preis."
            })
            addView(key)
        }
        val d = AlertDialog.Builder(this)
            .setTitle("3/4 · Spritpreise (optional)")
            .setView(box)
            .setPositiveButton("Weiter", null)
            .setNeutralButton("Schlüssel beantragen", null)
            .setCancelable(false)
            .create()
        d.show()
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://creativecommons.tankerkoenig.de")))
            } catch (e: Exception) {
                toast("Kein Browser gefunden")
            }
        }
        d.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val k = key.text.toString().trim()
            if (k.isNotEmpty()) {
                engine.apiKey = k
                engine.autoPrice = true
                engine.saveSettings()
                engine.refreshPrice()
            }
            d.dismiss()
            AlertDialog.Builder(this)
                .setTitle("4/4 · OBD-Adapter")
                .setMessage(
                    "Adapter in die OBD-Buchse stecken (Fahrerseite unter dem Lenkrad) und Zündung an.\n\n" +
                        "Dann „Adapter suchen“ wählen – die App findet und verbindet den Adapter selbst, " +
                        "Koppeln in den Bluetooth-Einstellungen ist nicht nötig. Fragt Android nach einer PIN: 1234.",
                )
                .setPositiveButton("Adapter wählen") { _, _ ->
                    finishSetup()
                    pickDevice()
                }
                .setNegativeButton("Erst Demo ansehen") { _, _ ->
                    finishSetup()
                    engine.startDemo()
                    updateDemoButton()
                }
                .setCancelable(false)
                .show()
        }
    }

    private fun finishSetup() {
        engine.prefs.edit().putBoolean("setupDone", true).apply()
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

    private fun showPerf() {
        if (!needConnection()) return
        val modes = PerfMode.entries
        val labels = modes.map { m -> m.label + (engine.bestPerf(m)?.let { "   (Bestwert ${fmt(it)} s)" } ?: "") }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Leistungsmessung")
            .setItems(labels) { _, i -> startPerf(modes[i]) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun startPerf(mode: PerfMode) {
        val d = AlertDialog.Builder(this)
            .setTitle(mode.label)
            .setMessage("Nur wo es sicher und erlaubt ist.\n\n" + PerfRun(mode).hint())
            .setPositiveButton("Beenden", null)
            .create()
        d.setOnDismissListener {
            perfDialog = null
            engine.cancelPerf()
        }
        d.show()
        perfDialog = d
        engine.startPerf(mode)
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
            .setNegativeButton("In Ordner") { _, _ -> saveDiagToFolder() }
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
        sb.append("LEERLAUF (Drosselklappe)\n")
        sb.append(engine.idleVerdict() ?: "Noch keine Messung – braucht etwas Leerlauf mit warmem Motor (über 80 °C).")
        sb.append("\n\nTHERMOSTAT\n")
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
        sb.append("\n\nKÜHLERLÜFTER\n")
        sb.append(
            engine.fanFinding()
                ?: "Noch nicht beobachtet. Das geht nur im Stand mit sehr warmem Motor (über 97 °C), z. B. im Stau im Sommer. Im Winter kommt das selten vor.",
        )
        sb.append("\n\nZÜNDAUSSETZER IM LEERLAUF\n")
        sb.append(
            engine.misfireFinding()?.text()
                ?: "Noch keine Messung. Braucht mindestens 2 Minuten Leerlauf mit warmem Motor.",
        )
        sb.append("\n\nTACHO UND GPS\n")
        val speedo = engine.speedo.finding()
        sb.append(
            speedo?.text()
                ?: "Wird gemessen, sobald GPS an ist: braucht etwa 3 Minuten gleichmäßige Fahrt über 40 km/h " +
                "(bisher ${(engine.speedo.seconds / 60).toInt()} min).",
        )
        if (engine.speedFactor != 1.0) {
            sb.append(String.format(Locale.GERMANY, "\nKorrektur aktiv: Geschwindigkeit × %.3f", engine.speedFactor))
        }
        sb.append("\n\nWINTERSTART (BATTERIE BEI KÄLTE)\n")
        sb.append(
            engine.winterFinding()?.text()
                ?: "Noch keine Messung. Braucht einen Start mit kaltem Motor, bei dem die App schon vor dem Anlassen verbunden ist " +
                "(Zündung an, kurz warten, dann starten).",
        )
        sb.append("\n\nHinweis: Die Prüfungen sind Hinweise aus den OBD-Werten, keine Werkstatt-Diagnose.")
        val b = AlertDialog.Builder(this)
            .setTitle("Fahrzeug-Check – ${PROFILES[engine.profileIndex].name}")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString()).apply { typeface = Typeface.DEFAULT }) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Lambda-Test") { _, _ -> showLambdaTest() }
        when {
            engine.speedFactor != 1.0 -> b.setNegativeButton("Korrektur aus") { _, _ ->
                engine.resetSpeedCorrection()
                toast("Tacho-Korrektur ausgeschaltet")
            }
            speedo != null && speedo.severity == Severity.HINT -> b.setNegativeButton("Tacho-Korrektur") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Geschwindigkeit nach GPS korrigieren?")
                    .setMessage(
                        "Ab jetzt rechnet die App Geschwindigkeit, Kilometer, Verbrauch pro 100 km und Reichweite mit dem GPS-Wert. " +
                            "Danach am besten den Verbrauchs-Faktor beim nächsten Volltanken neu abgleichen.",
                    )
                    .setPositiveButton("Übernehmen") { _, _ ->
                        engine.applySpeedCorrection()
                        toast("Korrektur übernommen")
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
        }
        b.show()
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
                REQ_BACKUP_TREE -> {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    engine.setBackupFolder(uri)
                    engine.autoBackup(force = true) { err ->
                        toast(err?.let { "Sicherung fehlgeschlagen: $it" } ?: "Automatische Sicherung eingerichtet – erste Sicherung gespeichert")
                    }
                }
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
        box.addView(TextView(this).apply {
            text = "HU fällig (Monat/Jahr, z. B. 05/2027):"
            setPadding(0, dp(12), 0, 0)
        })
        val huField = EditText(this).apply {
            setText(engine.huText())
            hint = "MM/JJJJ"
            setSingleLine(true)
        }
        box.addView(huField)
        engine.hu()?.let { (mo, y) ->
            val days = Hu.daysLeft(mo, y, System.currentTimeMillis())
            box.addView(TextView(this).apply {
                text = if (days < 0) "HU überfällig!" else "noch $days Tage"
                setTextColor(if (days < 30) Theme.AMBER else Theme.MUTED)
            })
        }
        var oilChanged = false
        val rows = m.items.map { item ->
            if (item.id == "oil") engine.oilWear()?.let { (eff, real, interval) ->
                box.addView(TextView(this).apply {
                    text = "Ölwechsel nach Belastung: ${eff.toInt()} von $interval km verbraucht " +
                        "(${real.toInt()} km gefahren – Kurzstrecken und kalte Fahrten zählen mehr)"
                    setTextColor(if (eff >= interval * 0.9) Theme.AMBER else Theme.MUTED)
                    setPadding(0, dp(14), 0, 0)
                })
            }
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
                    if (now == null) {
                        toast("Erst den Kilometerstand eintragen")
                    } else {
                        done.setText(now.toLong().toString())
                        if (item.id == "oil") oilChanged = true
                    }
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
                val hu = huField.text.toString()
                if (hu.isBlank() || Hu.parse(hu) != null) engine.setHu(hu) else toast("HU-Datum nicht erkannt (Format 05/2027)")
                if (oilChanged) engine.markOilChanged()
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
        val month = engine.monthCost()
        sb.append("\nSpritkosten diesen Monat: ${fmt(month, 2)} €")
        if (engine.budget > 0) {
            sb.append(" von ${fmt(engine.budget, 0)} € Budget (${(month / engine.budget * 100).toInt()} %)\n")
            val c = java.util.Calendar.getInstance()
            val day = c.get(java.util.Calendar.DAY_OF_MONTH)
            val days = c.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
            if (day >= 5) sb.append("Hochgerechnet auf den Monat: ${fmt(month / day * days, 0)} €\n")
        } else {
            sb.append("\n(Monatsbudget in den Einstellungen festlegen)\n")
        }
        PerfMode.entries.forEach { m -> engine.bestPerf(m)?.let { sb.append("\nBestwert ${m.label}: ${fmt(it)} s") } }
        engine.bestPower()?.let { sb.append("\nLeistung am Rad (geschätzt): ca. ${it.toInt()} PS") }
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
                r.stored.forEach { sb.append("• $it – ${DtcInfo.describe(it)}\n").append(explainCode(it, r.freeze)) }
            }
            if (r.pending.isNotEmpty()) {
                sb.append("\nSporadisch / noch nicht bestätigt:\n")
                r.pending.forEach { sb.append("• $it – ${DtcInfo.describe(it)}\n").append(explainCode(it, r.freeze)) }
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
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(monoText(sb.toString().substringBefore("\nLetzte Fahrten:")))
            addView(TextView(this@MainActivity).apply {
                text = "Letzte Fahrten – antippen für Zweck (privat/dienstlich):"
                setPadding(dp(24), dp(4), dp(24), dp(4))
                setTextColor(Theme.MUTED)
            })
        }
        val metas = engine.metas()
        records.takeLast(50).asReversed().forEach { r ->
            val m = metas[r.startMs]
            val cat = m?.takeIf { it.category != 0 || it.purpose.isNotEmpty() }
                ?.let { "  [" + TripMeta.CATEGORIES[it.category] + (if (it.purpose.isNotEmpty()) ": ${it.purpose}" else "") + "]" } ?: ""
            val route = m?.takeIf { it.startAddr.isNotEmpty() }?.let { "\n   ${it.startAddr} → ${it.endAddr}" } ?: ""
            box.addView(monoText(
                "${df.format(Date(r.startMs))}  ${fmt(r.km)} km  Ø ${r.avgPer100?.let { fmt(it) } ?: "–"}  ${fmt(r.cost, 2)} €" +
                    (if (r.eco >= 0) "  Eco ${r.eco}" else "") + cat + route,
            ).apply {
                setTextIsSelectable(false)
                setPadding(dp(24), dp(6), dp(24), dp(6))
                background = ripple(4)
                setOnClickListener { editTripPurpose(r) }
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Fahrtenbuch")
            .setView(ScrollView(this).apply { addView(box) })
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
            .setNeutralButton("Nicht voll? Restmenge") { _, _ -> showTankLevel() }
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

    /** The Bora has no fuel level over OBD: estimate from the gauge. */
    private fun showTankLevel() {
        val levels = listOf(
            "Reserve (Lampe an)" to 0.12, "¼" to 0.25, "½" to 0.5, "¾" to 0.75, "voll" to 1.0,
        )
        val items = listOf("Restmenge in Litern eingeben …") + levels.map { it.first }
        AlertDialog.Builder(this)
            .setTitle("Wie viel ist noch im Tank?")
            .setItems(items.toTypedArray()) { _, i ->
                if (i == 0) {
                    showTankLiters()
                } else {
                    engine.setTankLevel(levels[i - 1].second)
                    toast("Reichweite wird ab jetzt geschätzt. Genauer wird es nach dem nächsten Volltanken („Tanken“).")
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /** Rest in the tank by hand, e.g. "about 40 l left". */
    private fun showTankLiters() {
        val size = engine.tank.tankSizeL
        val input = EditText(this).apply {
            hint = "z. B. 40"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            engine.tank.restL?.let { setText(fmt(it, 0)) }
            selectAll()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Ungefähr wie viele Liter sind noch drin? (Tank: ${fmt(size, 0)} l)"
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Restmenge im Tank")
            .setView(box)
            .setPositiveButton("Speichern") { _, _ ->
                val l = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (l == null || l < 0 || l > size * 1.1) {
                    toast("Bitte eine Literzahl zwischen 0 und ${fmt(size, 0)} eingeben")
                    return@setPositiveButton
                }
                engine.setTankRest(l.coerceAtMost(size))
                toast("${fmt(l, 0)} l im Tank – die Reichweite wird ab jetzt daraus berechnet")
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Settings ----------

    private fun showSettings() {
        // One page per group; tabs on top switch between them (all fields stay alive for saving).
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
        }
        val pages = ArrayList<Pair<String, LinearLayout>>()
        var box = root
        fun section(name: String) {
            val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            pages += name to page
            root.addView(page)
            box = page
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

        section("Fahrzeug")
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

        section("Allgemein")
        label("Hintergrund")
        val autostart = check("Beim Einschalten der OttoScreen automatisch verbinden", engine.autostart)
        val openOnBoot = check("Dabei auch die App öffnen (braucht „Über anderen Apps einblenden“)", engine.openOnBoot)
        val overlay = check("Schwebende Verbrauchsanzeige über CarPlay", engine.overlay)
        val overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        box.addView(Button(this).apply {
            isAllCaps = false
            text = if (overlayOk) "„Über anderen Apps einblenden“: erlaubt ✓" else "„Über anderen Apps einblenden“ erlauben …"
            setOnClickListener { openOverlaySettings() }
        })
        val autoPip = check(
            "Beim Verlassen als Mini-Fenster weiterlaufen (Bild-in-Bild, ohne Sonderberechtigung)",
            engine.prefs.getBoolean("autoPip", false),
        )
        val voice = check("Sprachansagen für Warnungen", engine.voice)
        val record = check("Fahrten aufzeichnen (Diagramme, Karte per GPS)", engine.record)
        val greet = check("Begrüßung beim Losfahren (Batterie, Reichweite, Spritpreis)", engine.greet)
        val shift = check("Schaltblitz", engine.shiftLight)
        val mixture = check("Warnungen zu Gemisch und Lambdasonde (mager/fett) anzeigen", engine.mixtureWarnings)
        label("Schaltpunkt (U/min)")
        val shiftRpm = number(engine.shiftRpm.toString())
        label("Nachtmodus")
        val night = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            listOf("automatisch", "immer", "aus").forEachIndexed { i, t ->
                addView(RadioButton(this@MainActivity).apply {
                    id = 2000 + i
                    text = t
                })
            }
            this.check(2000 + engine.nightMode)
        }
        box.addView(night)
        label("Tank-Assistent: günstigste Tankstelle ansagen unter … km Reichweite (0 = aus)")
        val assist = number(engine.tankAssistKm.toString())
        label("Monatsbudget Sprit in € (leer = aus)")
        val budget = number(if (engine.budget > 0) engine.budget.toInt().toString() else "")
        label("Fahrzeuggewicht mit Fahrer in kg (für die Leistungsschätzung)")
        val mass = number(engine.massKg.toString())
        section("Sicherung")
        label("Automatische Sicherung (täglich in einen Ordner, z. B. Google Drive oder USB)")
        val backupBtn = Button(this).apply {
            isAllCaps = false
            text = engine.backupFolder()?.let { "Ordner gewählt – ändern/aus" } ?: "Ordner wählen"
            setOnClickListener {
                if (engine.backupFolder() != null) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Automatische Sicherung")
                        .setItems(arrayOf("Anderen Ordner wählen", "Jetzt sichern", "Diagnose-Protokoll jetzt speichern", "Ausschalten")) { _, i ->
                            when (i) {
                                0 -> chooseBackupFolder()
                                1 -> engine.autoBackup(force = true) { err -> toast(err?.let { "Fehlgeschlagen: $it" } ?: "Gesichert") }
                                2 -> saveDiagToFolder()
                                3 -> {
                                    engine.setBackupFolder(null)
                                    text = "Ordner wählen"
                                }
                            }
                        }
                        .show()
                } else {
                    chooseBackupFolder()
                }
            }
            box.addView(this)
        }
        val exportTrips = check(
            "Nach jeder Fahrt Aufzeichnung und Diagnose-Protokoll in diesen Ordner legen",
            engine.exportTrips,
        )
        val autoUpdate = check("Täglich nach App-Updates suchen", engine.prefs.getBoolean("autoUpdate", true))

        section("Sprit & Tank")
        label("Spritpreis")
        val auto = check("Automatisch (E5, Ø 7 Tage, Tankstellen im Umkreis von 10 km)", engine.autoPrice)
        label("Tankerkönig-API-Schlüssel (kostenlos auf creativecommons.tankerkoenig.de)")
        val key = EditText(this).apply {
            setText(engine.apiKey)
            setSingleLine(true)
            box.addView(this)
        }
        box.addView(Button(this).apply {
            text = "Schlüssel aus Ordner laden (Datei „tankerkoenig…“)"
            isAllCaps = false
            setOnClickListener {
                engine.loadKeyFromFolder { msg ->
                    key.setText(engine.apiKey)
                    if (msg.contains("übernommen")) auto.isChecked = true
                    toast(msg)
                }
            }
        })
        label("Preisalarm: Benachrichtigung, wenn E5 in der Nähe höchstens so viel kostet (€/l, leer = aus)")
        val alarm = number(if (engine.alarmPrice > 0) String.format(Locale.US, "%.3f", engine.alarmPrice) else "")
        label("Spritpreis manuell / Ersatz (€/l)")
        val price = number(String.format(Locale.US, "%.3f", engine.manualPrice))
        label("Tankgröße (l)")
        val tankSize = number(String.format(Locale.US, "%.0f", engine.tank.tankSizeL))
        label("Korrekturfaktor Verbrauch")
        val cal = number(String.format(Locale.US, "%.2f", engine.calc.calibration))

        val tg = engine.telegram
        section("Telegram")
        label("Telegram (Fahrten und Warnungen aufs Handy)")
        val tgStatus = TextView(this).apply {
            setTextColor(Theme.MUTED)
            text = telegramStatus()
            box.addView(this)
        }
        val tgOn = check("Telegram-Nachrichten senden", tg.enabled)
        box.addView(Button(this).apply {
            text = "Bot-Token aus Ordner laden (Datei „telegram…“)"
            isAllCaps = false
            setOnClickListener {
                toast("Lade …")
                engine.loadTelegramFromFolder { msg ->
                    tgOn.isChecked = tg.enabled
                    tgStatus.text = telegramStatus()
                    toast(msg)
                }
            }
        })
        box.addView(Button(this).apply {
            text = "Chat verbinden (vorher /start an den Bot schreiben)"
            isAllCaps = false
            setOnClickListener {
                engine.connectTelegram { msg ->
                    tgOn.isChecked = tg.enabled
                    tgStatus.text = telegramStatus()
                    toast(msg)
                }
            }
        })
        box.addView(Button(this).apply {
            text = "Mit dem Handy einrichten (QR-Code)"
            isAllCaps = false
            setOnClickListener {
                showPhoneSetup { msg ->
                    tgOn.isChecked = tg.enabled
                    tgStatus.text = telegramStatus()
                    key.setText(engine.apiKey)
                    if (engine.autoPrice) auto.isChecked = true
                    toast(msg)
                }
            }
        })
        val tgTrips = check("Zusammenfassung nach jeder Fahrt", tg.sendTrips)
        val tgWarn = check("Warnungen, neue Fehler, Preisalarm", tg.sendWarnings)
        val tgDiag = check("Diagnose-Protokoll nach jeder Fahrt (als Datei)", tg.sendDiag)

        AlertDialog.Builder(this)
            .setTitle("Einstellungen")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val tabRow = LinearLayout(this@MainActivity).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
                val tabButtons = ArrayList<Button>()
                fun show(i: Int) {
                    pages.forEachIndexed { k, pg -> pg.second.visibility = if (k == i) View.VISIBLE else View.GONE }
                    tabButtons.forEachIndexed { k, bt -> bt.alpha = if (k == i) 1f else 0.5f }
                    engine.prefs.edit().putInt("settingsTab", i).apply()
                }
                pages.forEachIndexed { i, pg ->
                    tabButtons += Button(this@MainActivity).apply {
                        text = pg.first
                        isAllCaps = false
                        setOnClickListener { show(i) }
                        tabRow.addView(this)
                    }
                }
                addView(android.widget.HorizontalScrollView(this@MainActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(tabRow)
                })
                addView(ScrollView(this@MainActivity).apply { addView(root) })
                show(engine.prefs.getInt("settingsTab", 0).coerceIn(0, pages.size - 1))
            })
            .setPositiveButton("Speichern") { _, _ ->
                fun num(e: EditText) = e.text.toString().replace(',', '.').toDoubleOrNull()
                engine.autoPrice = auto.isChecked
                engine.apiKey = key.text.toString().trim()
                tg.enabled = tgOn.isChecked && tg.token.isNotBlank()
                tg.sendTrips = tgTrips.isChecked
                tg.sendWarnings = tgWarn.isChecked
                tg.sendDiag = tgDiag.isChecked
                if (tg.ready) tg.flush()
                engine.autostart = autostart.isChecked
                engine.openOnBoot = openOnBoot.isChecked
                engine.overlay = overlay.isChecked
                val voiceNew = voice.isChecked && !engine.voice
                engine.voice = voice.isChecked
                engine.record = record.isChecked
                engine.greet = greet.isChecked
                engine.shiftLight = shift.isChecked
                engine.mixtureWarnings = mixture.isChecked
                num(shiftRpm)?.toInt()?.takeIf { it in 1500..7000 }?.let { engine.shiftRpm = it }
                engine.nightMode = (night.checkedRadioButtonId - 2000).coerceIn(0, 2)
                nightApplied = null
                engine.tankAssistKm = num(assist)?.toInt()?.coerceIn(0, 300) ?: 0
                engine.budget = num(budget)?.takeIf { it > 0 } ?: 0.0
                num(mass)?.toInt()?.takeIf { it in 600..3000 }?.let { engine.massKg = it }
                engine.prefs.edit().putBoolean("autoUpdate", autoUpdate.isChecked)
                    .putBoolean("autoPip", autoPip.isChecked).apply()
                engine.exportTrips = exportTrips.isChecked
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
                    openOverlaySettings()
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Trip end summary ----------

    private fun showSummary(t: TripSummary) {
        if (isFinishing) return
        val r = t.record
        val sb = StringBuilder()
        sb.append("${fmt(r.km)} km in ${r.durationS / 60} min\n")
        sb.append("Ø ${r.avgPer100?.let { fmt(it) } ?: "–"} l/100 km · ${fmt(r.liters, 2)} l · ${fmt(r.cost, 2)} €\n")
        if (r.eco >= 0) sb.append("Eco-Note ${r.eco}/100\n")
        t.comparison?.let { sb.append("\n$it\n") }
        t.ghost?.let { sb.append("$it\n") }
        if (t.hints.isNotEmpty()) sb.append("\nTipps:\n").append(t.hints.joinToString("\n") { "• $it" }).append('\n')
        if (t.achievements.isNotEmpty()) {
            sb.append("\nNeuer Erfolg:\n").append(t.achievements.joinToString("\n") { "★ ${it.title} – ${it.description}" }).append('\n')
        }
        val text = sb.toString().trimEnd()
        AlertDialog.Builder(this)
            .setTitle("Fahrt beendet")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setNeutralButton("Kosten teilen") { _, _ ->
                val items = (2..5).map { Coach.split(r.cost, it) }.toTypedArray()
                AlertDialog.Builder(this).setTitle("Kosten teilen (${fmt(r.cost, 2)} €)").setItems(items, null)
                    .setPositiveButton("OK", null).show()
            }
            .setNegativeButton("Als Bild teilen") { _, _ -> shareSummaryImage(text) }
            .show()
    }

    /** Draws the summary as a picture and shares it (Android 10+, otherwise as text). */
    private fun shareSummaryImage(text: String) {
        if (Build.VERSION.SDK_INT < 29) {
            share("Meine Fahrt", text)
            return
        }
        val w = 1080
        val lines = text.lines()
        val h = 220 + lines.size * 56
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.drawColor(Theme.BG)
        val head = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.GREEN
            textSize = 64f
            typeface = Typeface.DEFAULT_BOLD
        }
        val body = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.TEXT
            textSize = 40f
        }
        c.drawText("OBD2 Board · Fahrt", 60f, 110f, head)
        lines.forEachIndexed { i, l -> c.drawText(l, 60f, 200f + i * 56, body) }
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "obd2-board-fahrt-${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/OBD2 Board")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(uri)!!.use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Fahrt teilen"))
        } catch (e: Exception) {
            share("Meine Fahrt", text)
        }
    }

    // ---------- Engine health ----------

    private fun showHealth() {
        val entries = engine.health()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val hints = HealthTrend.hints(entries)
        box.addView(TextView(this).apply {
            text = when {
                entries.size < 8 -> "Die App sammelt nach jeder Fahrt ein paar Kennwerte des Motors (bisher ${entries.size}). " +
                    "Ab etwa 8 Fahrten erkennt sie Veränderungen."
                hints.isEmpty() -> "✓ Keine auffälligen Veränderungen."
                else -> hints.joinToString("\n\n") { "⚠ $it" }
            }
            setTextColor(if (hints.isEmpty()) Theme.TEXT else Theme.AMBER)
            setPadding(dp(8), 0, dp(8), dp(8))
        })
        HealthValue.entries.forEach { v ->
            box.addView(SeriesChart(this).apply {
                title = v.label
                unit = v.unit
                points = entries.mapNotNull { e -> v.get(e)?.let { e.ms to it } }
            }, lp(match, dp(150)).apply { topMargin = dp(10) })
        }
        AlertDialog.Builder(this)
            .setTitle("Motorgesundheit – ${PROFILES[engine.profileIndex].name}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Schließen", null)
            .show()
    }

    // ---------- Fault history ----------

    private fun showDtcHistory() {
        val list = engine.dtcHistory.entries
        val df = SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY)
        val sb = StringBuilder()
        if (list.isEmpty()) sb.append("Noch keine Fehler aufgetreten (seit es die Historie gibt).")
        list.forEach { e ->
            sb.append("${e.code} – ${DtcInfo.describe(e.code)}\n")
            sb.append("  erstmals ${df.format(Date(e.firstMs))}")
            if (e.firstKm > 0) sb.append(" bei ${e.firstKm.toLong()} km")
            sb.append(", zuletzt ${df.format(Date(e.lastMs))}, ${e.count}× aufgetreten\n")
            if (e.freeze.isNotEmpty()) sb.append("  Freeze Frame: ${e.freeze}\n")
            sb.append('\n')
        }
        AlertDialog.Builder(this)
            .setTitle("Fehler-Historie")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString().trimEnd()).apply { typeface = Typeface.DEFAULT }) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Teilen") { _, _ -> share("Fehler-Historie", sb.toString()) }
            .setNegativeButton("Leeren") { _, _ ->
                AlertDialog.Builder(this).setTitle("Historie löschen?")
                    .setMessage("Der Fehlerspeicher im Auto bleibt unverändert.")
                    .setPositiveButton("Löschen") { _, _ -> engine.clearDtcHistory() }
                    .setNegativeButton("Abbrechen", null).show()
            }
            .show()
    }

    // ---------- Routes ----------

    private fun showRoutes() {
        val routes = engine.routes()
        if (routes.isEmpty()) {
            toast("Noch keine Strecke mehrfach gefahren. Die App erkennt Strecken an Start und Ziel (GPS).")
            return
        }
        val df = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        val sb = StringBuilder()
        routes.take(10).forEach { r ->
            sb.append("${r.name}\n")
            sb.append("  ${r.count} Fahrten, Ø ${fmt(r.avgKm)} km\n")
            r.bestConsumption?.let { (t, _) -> sb.append("  sparsamste: ${df.format(Date(t.startMs))}, ${t.avgPer100?.let { fmt(it) }} l/100 km\n") }
            r.fastest?.let { (t, _) -> sb.append("  schnellste: ${df.format(Date(t.startMs))}, ${t.durationS / 60} min\n") }
            r.byTimeOfDay().forEach { (label, min, per100) ->
                sb.append("  $label: Ø ${min.toInt()} min" + (per100?.let { ", ${fmt(it)} l/100 km" } ?: "") + "\n")
            }
            sb.append('\n')
        }
        sb.append("Auf bekannten Strecken fährst du automatisch gegen deine sparsamste Fahrt " +
            "(Kachel „Gegner“ oder Anzeige unter dem Verbrauch).")
        AlertDialog.Builder(this)
            .setTitle("Meine Strecken")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString()).apply { typeface = Typeface.DEFAULT }) })
            .setPositiveButton("Schließen", null)
            .show()
    }

    // ---------- Heat map ----------

    private fun showHeatmap() {
        val map = HeatMapView(this)
        val info = TextView(this).apply {
            text = "Lade Aufzeichnungen …"
            setPadding(dp(16), dp(4), dp(16), dp(4))
            setTextColor(Theme.MUTED)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info)
            addView(map, lp(match, (resources.displayMetrics.heightPixels * 0.62).toInt()))
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Verbrauchs-Karte")
            .setView(box)
            .setPositiveButton("Schließen", null)
            .setNeutralButton("−", null)
            .setNegativeButton("+", null)
            .create()
        d.show()
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { map.zoom(-1) }
        d.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener { map.zoom(1) }
        engine.recorder.flush()
        val files = engine.recorder.list().filter { !it.name.contains("demo") }
        Thread {
            val tracks = files.map { Tracks.simplify(Recorder.read(it)) }.filter { it.size >= 2 }
            runOnUiThread {
                map.tracks = tracks
                info.text = if (tracks.isEmpty()) "Noch keine Fahrten mit GPS."
                else "${tracks.size} Fahrten · Linienfarbe = Verbrauch (grün sparsam, rot viel). Verschieben mit dem Finger, zoomen mit zwei Fingern oder +/−."
            }
        }.start()
    }

    // ---------- Achievements ----------

    private fun showAchievements() {
        val have = engine.achievements()
        val sb = StringBuilder("${have.size} von ${Achievements.ALL.size} freigeschaltet\n\n")
        Achievements.ALL.forEach { a ->
            sb.append(if (a.id in have) "★ " else "☆ ").append(a.title).append("\n   ").append(a.description).append("\n")
        }
        AlertDialog.Builder(this)
            .setTitle("Erfolge")
            .setView(ScrollView(this).apply { addView(monoText(sb.toString().trimEnd()).apply { typeface = Typeface.DEFAULT }) })
            .setPositiveButton("Schließen", null)
            .show()
    }

    // ---------- Tax logbook ----------

    private fun showTaxLog() {
        AlertDialog.Builder(this)
            .setTitle("Fahrtenbuch fürs Finanzamt")
            .setMessage(
                "Exportiert alle Fahrten mit Datum, Uhrzeit, km-Stand, Strecke, Art (privat / dienstlich / Arbeitsweg), " +
                    "Zweck und Adressen als Tabelle (CSV, öffnet in Excel).\n\n" +
                    "Zweck und Art trägst du im Fahrtenbuch ein: „Fahrten“ → Fahrt antippen.\n\n" +
                    "Wichtig: Das ist eine Hilfe, kein vom Finanzamt anerkanntes elektronisches Fahrtenbuch " +
                    "(dafür muss es nachträglich unveränderbar sein). Den km-Stand bitte unter Wartung " +
                    "vom Tacho übernehmen.",
            )
            .setPositiveButton("Exportieren") { _, _ ->
                share("Fahrtenbuch", TripMeta.taxCsv(engine.store.load(), engine.metas()))
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun editTripPurpose(r: TripRecord) {
        val m = engine.metas()[r.startMs] ?: TripMeta(r.startMs)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val group = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            TripMeta.CATEGORIES.forEachIndexed { i, c ->
                addView(RadioButton(this@MainActivity).apply {
                    id = 3000 + i
                    text = c
                })
            }
            this.check(3000 + m.category.coerceIn(0, 2))
        }
        box.addView(group)
        val purpose = EditText(this).apply {
            setText(m.purpose)
            hint = "Zweck / Kunde (z. B. Termin Firma Müller)"
            setSingleLine(true)
        }
        box.addView(purpose)
        if (m.startAddr.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "${m.startAddr} → ${m.endAddr}"
                setTextColor(Theme.MUTED)
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Fahrt " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY).format(Date(r.startMs)))
            .setView(box)
            .setPositiveButton("Speichern") { _, _ ->
                engine.setTripPurpose(r.startMs, group.checkedRadioButtonId - 3000, purpose.text.toString().trim())
                toast("Gespeichert")
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---------- Cause-finding diagnosis ----------

    private fun coolantFindingObj(): Finding? = engine.coolantFinding()?.let { t ->
        val sev = when {
            t.startsWith("⚠") -> Severity.WARN
            t.startsWith("✓") -> Severity.OK
            else -> Severity.HINT
        }
        Finding(sev, t.lineSequence().first().drop(2), "")
    }

    private fun explainCode(code: String, freeze: FreezeFrame?): String =
        DtcKnowledge.explain(code, freeze, engine.mixture.finding(), coolantFindingObj())

    private fun showCauses() {
        val m = engine.mixture
        val sb = StringBuilder()
        sb.append("GEMISCH NACH LASTBEREICH\n")
        sb.append("Wie viel Kraftstoff das Steuergerät bei warmem Motor zugibt (+) oder wegnimmt (−):\n")
        LoadZone.entries.forEach { z ->
            val v = m.value(z)
            val mins = (m.seconds[z.ordinal] / 60).toInt()
            sb.append("  ${z.label}: ")
            sb.append(v?.let { String.format(Locale.GERMANY, "%+.1f %%", it) } ?: "noch zu wenig Daten")
            sb.append("  ($mins min gemessen)\n")
        }
        sb.append("  Normal ist etwa −8 bis +8 %.\n\n")
        sb.append(
            m.finding()?.text()
                ?: "Noch nicht genug Daten. Nötig sind mit warmem Motor etwa 2 Minuten Leerlauf und 3 Minuten normale Fahrt. " +
                "Liefert der Bora keine Langzeit-Korrektur, bleibt dieser Teil leer.",
        )
        sb.append("\n\nTEMPERATURGEBER (G62) UND THERMOSTAT\n")
        sb.append(engine.coolantFinding() ?: "Wird nach der nächsten Fahrt mit mindestens 10 Minuten Strecke ausgewertet.")
        sb.append("\n\nFEHLERSPEICHER\n")
        val dtc = engine.lastDtc
        val codes = dtc?.let { it.stored + it.pending }
            ?: engine.dtcHistory.entries.filter { System.currentTimeMillis() - it.lastMs < 30L * 86_400_000 }.map { it.code }
        if (dtc == null) sb.append("(Noch nicht ausgelesen seit dem Start. Unten auf „Fehler“ tippen für den aktuellen Stand.)\n")
        if (codes.isEmpty()) {
            sb.append("Keine Fehler gespeichert.")
        } else {
            codes.distinct().forEach { c ->
                sb.append("• $c – ${DtcInfo.describe(c)}\n").append(explainCode(c, dtc?.freeze)).append("\n")
            }
        }
        sb.append("\n\nHinweise, keine Werkstatt-Diagnose. Preise sind grobe Richtwerte für Teile.")
        val tv = TextView(this).apply {
            text = sb.toString().trim()
            setTextColor(Theme.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setLineSpacing(0f, 1.15f)
        }
        AlertDialog.Builder(this)
            .setTitle("Ursachen-Diagnose – ${PROFILES[engine.profileIndex].name}")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Gemisch zurücksetzen") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("Gemisch-Werte neu sammeln? Sinnvoll nach einer Reparatur, z. B. neuer Unterdruckschlauch oder Lambdasonde.")
                    .setPositiveButton("Zurücksetzen") { _, _ -> engine.resetMixture() }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
            .show()
    }

    // ---------- Storage ----------

    private fun showStorage() {
        fun mb(b: Long) = String.format(Locale.GERMANY, "%.1f MB", b / 1048576.0)
        val tiles = OsmTiles.cacheFolder(this)
        val rec = engine.recorder
        val count = rec.list().size
        val diagBytes = listOf("diagnose.log", "diagnose.log.1").sumOf { java.io.File(filesDir, it).length() }
        val other = (filesDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L) - diagBytes
        val total = rec.totalBytes() + Recorder.folderBytes(tiles) + diagBytes + other
        val free = filesDir.usableSpace
        val text = "OBD2 Board belegt insgesamt ${mb(total)}:\n\n" +
            "• Fahrt-Aufzeichnungen: ${mb(rec.totalBytes())} ($count Fahrten, höchstens 100 bzw. ${mb(Recorder.MAX_BYTES)})\n" +
            "• Kartenkacheln: ${mb(Recorder.folderBytes(tiles))} (höchstens ${mb(OsmTiles.MAX_CACHE_BYTES)})\n" +
            "• Diagnose-Protokoll: ${mb(diagBytes)} (höchstens etwa 3 MB)\n" +
            "• Fahrtenbuch, Einstellungen und Rest: ${mb(other)}\n\n" +
            "Frei auf der OttoScreen: ${mb(free)}\n\n" +
            "Die App löscht von selbst die ältesten Aufzeichnungen und Kacheln, wenn die Grenzen erreicht sind. " +
            "Fahrtenbuch und Statistik bleiben dabei erhalten."
        AlertDialog.Builder(this)
            .setTitle("Speicherplatz")
            .setMessage(text)
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Kartenkacheln löschen") { _, _ ->
                tiles.listFiles()?.forEach { it.delete() }
                toast("Kartenkacheln gelöscht")
            }
            .setNegativeButton("Alte Fahrten löschen") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Alte Aufzeichnungen löschen?")
                    .setMessage("Behalten werden die letzten 10 Fahrten. Fahrtenbuch und Statistik bleiben erhalten, nur Diagramme und Karten der älteren Fahrten sind dann weg.")
                    .setPositiveButton("Löschen") { _, _ ->
                        rec.cleanup(keepCount = 10)
                        toast("Gelöscht")
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
            .show()
    }

    /** Saves the diagnostic log (and the running trip's recording) into the backup folder. */
    private fun saveDiagToFolder() {
        if (engine.backupFolder() == null) {
            toast("Erst einen Ordner wählen, z. B. in Google Drive")
            chooseBackupFolder()
            return
        }
        toast("Wird gespeichert …")
        engine.exportTripFiles(engine.recorder.file, System.currentTimeMillis()) { err ->
            toast(err?.let { "Fehlgeschlagen: $it" } ?: "Im Ordner gespeichert")
        }
    }

    private fun chooseBackupFolder() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                ),
                REQ_BACKUP_TREE,
            )
        } catch (e: Exception) {
            toast("Ordnerauswahl wird auf diesem Gerät nicht unterstützt")
        }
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
        shiftView = ShiftLightView(this).apply { visibility = if (engine.shiftLight) View.VISIBLE else View.GONE }
        ecoBar = EcoTrainerBar(this)
        coachText = text(14f, Theme.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        for (i in 0 until 4) {
            slotValue[i] = text(26f, num = true).apply { text = "–" }
            slotCaption[i] = caption("", 11f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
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
        nightOverlay = View(this).apply {
            setBackgroundColor(Color.argb(110, 0, 0, 0))
            isClickable = false
            isFocusable = false
            visibility = if (nightApplied == true) View.VISIBLE else View.GONE
        }
        root.addView(nightOverlay, FrameLayout.LayoutParams(match, match))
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
            TileKind.ECO -> {
                val r = st.ecoRatio
                (r?.let { val p = kotlin.math.round((it - 1) * 100).toInt(); (if (p > 0) "+" else "") + p } ?: "–") to when {
                    r == null -> Theme.MUTED
                    r < 0.97 -> Theme.GREEN
                    r > 1.15 -> Theme.RED
                    else -> Theme.TEXT
                }
            }
            TileKind.GHOST -> {
                val g = st.ghostDeltaL
                (g?.let { (if (it > 0) "+" else "") + fmt(it, 2) } ?: "–") to when {
                    g == null -> Theme.MUTED
                    g <= 0 -> Theme.GREEN
                    else -> Theme.RED
                }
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

    private fun coachRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(ecoBar.detached(), lp(dp(90), dp(8)).apply { rightMargin = dp(10) })
        addView(coachText.detached(), lp(0, wrap, 1f))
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
            addView(shiftView.detached(), lp(match, dp(10)).apply { topMargin = dp(4) })
            addView(bigRow(), lp(match, wrap).apply { topMargin = dp(2) })
            addView(segments.detached(), lp(match, dp(14)).apply { topMargin = dp(6) })
            addView(scaleRow(), lp(match, wrap).apply { topMargin = dp(3) })
            addView(coachRow(), lp(match, wrap).apply { topMargin = dp(6) })
            addView(graph.detached(), lp(match, 0, 1f).apply { topMargin = dp(8) })
            addView(tipText.detached(), lp(match, dp(26)).apply { topMargin = dp(4) })
        }

        // Low, wide screens (e.g. OttoScreen 1920×720): all four tiles in one row, so the range fits.
        val low = resources.configuration.screenHeightDp in 1 until 560
        for (i in 0 until 4) slotValue[i]?.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (low) 22f else 26f)
        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fun row(vararg v: View) = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                v.forEachIndexed { i, t -> addView(t, lp(0, wrap, 1f).apply { if (i > 0) leftMargin = dp(if (low) 6 else 10) }) }
            }
            if (low) {
                addView(row(tile(0), tile(1), tile(2), tile(3)))
            } else {
                addView(row(tile(0), tile(1)))
                addView(row(tile(2), tile(3)), lp(match, wrap).apply { topMargin = dp(10) })
            }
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
            setOnClickListener { showTankLiters() }
        }

        val rightContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tripCard(withAvgColumn = false))
            addView(tiles, lp(match, wrap).apply { topMargin = dp(if (low) 8 else 10) })
            addView(range, lp(match, wrap).apply { topMargin = dp(if (low) 8 else 10) })
        }
        // Scrolls instead of squeezing the cards if the screen is still too low.
        val right = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(rightContent)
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
            addView(shiftView.detached(), lp(match, dp(8)).apply { topMargin = dp(6) })
            addView(bigRow(), lp(match, wrap).apply { topMargin = dp(6) })
            addView(segments.detached(), lp(match, dp(12)).apply { topMargin = dp(6) })
            addView(coachRow(), lp(match, wrap).apply { topMargin = dp(6) })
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

    private fun telegramStatus(): String {
        val tg = engine.telegram
        val p = tg.pending()
        return when {
            tg.token.isBlank() -> "Noch kein Bot eingerichtet."
            tg.chatId.isBlank() -> "Bot ${BotTokenFile.masked(tg.token)} – Chat noch nicht verbunden."
            else -> "Bot ${BotTokenFile.masked(tg.token)} verbunden" + (if (p > 0) " · $p Nachricht(en) warten auf Internet" else "")
        }
    }

    /** Shows a QR code; the phone opens a page to paste the Telegram token and the Tankerkönig key. */
    private fun showPhoneSetup(changed: (String) -> Unit) {
        val url = engine.startPhoneSetup(changed)
        if (url == null) {
            AlertDialog.Builder(this)
                .setTitle("Kein WLAN")
                .setMessage("Die OttoScreen ist in keinem WLAN. Verbinde sie mit dem Hotspot deines Handys oder deinem WLAN und versuch es dann noch einmal.")
                .setPositiveButton("OK", null).show()
            return
        }
        val d = resources.displayMetrics.density
        val size = (260 * d).toInt()
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(url, com.google.zxing.BarcodeFormat.QR_CODE, size, size,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size) { i -> if (matrix.get(i % size, i / size)) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        val bmp = android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
            addView(android.widget.ImageView(this@MainActivity).apply { setImageBitmap(bmp) }, LinearLayout.LayoutParams(size, size))
            addView(TextView(this@MainActivity).apply {
                setTextColor(Theme.MUTED)
                setPadding(0, (10 * d).toInt(), 0, 0)
                text = "Mit der Handy-Kamera scannen. Das Handy muss im selben WLAN sein – beim Handy-Hotspot ist es das automatisch.\n\n" +
                    "Auf der Seite Bot-Token und/oder Tankerkönig-Schlüssel einfügen und abschicken.\n\n$url"
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Mit dem Handy einrichten")
            .setView(ScrollView(this).apply { addView(v) })
            .setPositiveButton("Fertig", null)
            .setOnDismissListener { engine.stopPhoneSetup() }
            .show()
    }

    /** A part was replaced: the checks start learning from scratch for it. */
    private fun showPartReplaced() {
        val parts = ReplacedPart.values()
        val history = engine.replacedParts()
        val df = java.text.SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY)
        val msg = if (history.isEmpty()) "Noch nichts eingetragen."
        else history.take(6).joinToString("\n") { "${df.format(java.util.Date(it.first))}: ${it.second} (${it.third} km)" }
        AlertDialog.Builder(this)
            .setTitle("Welches Teil wurde getauscht?")
            .setItems(parts.map { it.label }.toTypedArray()) { _, i ->
                val part = parts[i]
                AlertDialog.Builder(this)
                    .setTitle(part.label)
                    .setMessage(
                        "Die App verwirft die alten Messwerte dazu und lernt neu. " +
                            "Der Tausch wird mit Datum und km-Stand vermerkt.\n\nBisher:\n$msg",
                    )
                    .setPositiveButton("Getauscht") { _, _ ->
                        engine.partReplaced(part)
                        toast("${part.label} eingetragen – Messwerte werden neu gelernt")
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }
}

