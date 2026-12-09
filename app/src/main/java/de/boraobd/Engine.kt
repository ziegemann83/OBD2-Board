package de.boraobd

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class Profile(val name: String, val displacementL: Double)

val PROFILES = listOf(
    Profile("VW Bora 1.4 16V (APE)", 1.390),
    Profile("Skoda Octavia 1U 1.6", 1.595),
)

/** What the screen, the notification and the floating display show. */
data class LiveState(
    val sample: EngineSample,
    val value: Double?,
    val moving: Boolean,
    val fuelCut: Boolean,
    val tip: String?,
    val warning: Advice?,
    /** Engaged gear 1..5, null when clutch pressed / neutral / standing. */
    val gear: Int? = null,
)

/** All callbacks arrive on the main thread. */
interface EngineListener {
    fun onLive(state: LiveState) {}
    fun onStatus(text: String, ok: Boolean) {}
    fun onTripChanged() {}
    fun onTripFinished(r: TripRecord) {}
    fun onDtc(r: DtcResult) {}
    fun onLiveValues(values: List<LiveValue>?, error: String?) {}
    fun onReadiness(r: Readiness?, error: String?) {}
    fun onVehicleUnknown(fingerprint: String) {}
    fun onAccel(state: AccelTimer.State, resultS: Double?) {}
    fun onSettingsChanged() {}
    fun onLambda(progress: Double, result: LambdaTest.Result?, error: String?) {}
    fun onStations(list: List<Station>?, error: String?) {}
    fun onAdapterCheck(result: AdapterCheck.Result) {}
}

/**
 * Everything that has to keep running without the screen: connection, consumption,
 * logbook, tank, prices. One instance per app process; used by the screen and the service.
 */
class Engine private constructor(private val ctx: Context) : ObdListener {

    companion object {
        private const val PRICE_REFRESH_MS = 60 * 60 * 1000L
        val DEFAULT_TILES = listOf("SPEED", "RPM", "COOLANT", "VOLTAGE")

        @Volatile
        private var instance: Engine? = null

        fun get(context: Context): Engine =
            instance ?: synchronized(this) {
                instance ?: Engine(context.applicationContext).also { instance = it }
            }
    }

    enum class StartResult { OK, NO_PERMISSION, NO_BLUETOOTH, BLUETOOTH_OFF, NO_DEVICE }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<EngineListener>()
    val prefs: SharedPreferences = ctx.getSharedPreferences("bora-obd", Context.MODE_PRIVATE)
    val store = TripStore(File(ctx.filesDir, "fahrten.csv"))
    val diag = DiagLog()
    val calc = FuelCalculator()
    val tank = FuelTank()
    val graphData = GraphData()
    private val realTrip = TripTracker()
    private var demoTrip = TripTracker()
    var prices = PriceHistory.deserialize(prefs.getString("prices", null))
        private set
    val hourly = HourlyPrices.deserialize(prefs.getString("pricesHourly", null))
    private val smoothPer100 = Smoother()
    private val smoothLph = Smoother()
    private var lastSampleMs = 0L
    private var lastGraphMs = 0L
    private var samplesSinceSave = 0
    private var source: DataSource? = null
    private var accel: AccelTimer? = null
    private var lambda: LambdaTest? = null
    private var lambdaStartMs = 0L

    // Checks for the current drive
    val thermostat = ThermostatMonitor()
    val battery = BatteryMonitor()
    private val eco = EcoScore()

    /** Stations of the last price query, cheapest first. */
    var stations: List<Station> = emptyList()
        private set
    var stationsTime = 0L
        private set
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val spokenAt = HashMap<String, Long>()

    // Recording and GPS
    val recorder = Recorder(File(ctx.filesDir, "aufzeichnungen"))
    private var lastFix: Location? = null
    private var gpsOn = false
    private var demoKm = 0.0

    var connected = false
        private set
    var statusText = "Nicht verbunden"
        private set
    var statusOk = false
        private set
    var lastLive: LiveState? = null
        private set
    var priceInfo = ""
        private set

    // Settings
    var profileIndex = 0
        private set
    var manualPrice = 1.75
    var autoPrice = true
    var apiKey = ""
    var autostart = true
    var openOnBoot = false
    var overlay = false
    var voice = false
    var record = true
    /** Values of the dashboard tiles (names of [TileKind]). */
    var tiles: List<String> = DEFAULT_TILES
    /** Price alarm in €/l, 0 = off. */
    var alarmPrice = 0.0

    /** Set by the screen: the floating display is only shown while the app is not visible. */
    var activityVisible = false
        set(v) {
            field = v
            notifySettings()
        }

    val isDemo get() = source is DemoSource
    val trip: TripTracker get() = if (isDemo) demoTrip else realTrip
    val isRunning get() = source != null
    val accelState get() = accel?.state

    private val ticker = object : Runnable {
        override fun run() {
            if (!isDemo) realTrip.checkTimeout(System.currentTimeMillis())?.let { tripFinished(it) }
            listeners.forEach { it.onTripChanged() }
            main.postDelayed(this, 5000)
        }
    }

    private val priceRefresher = object : Runnable {
        override fun run() {
            refreshPrice()
            main.postDelayed(this, PRICE_REFRESH_MS)
        }
    }

    init {
        profileIndex = prefs.getInt("profile", 0).coerceIn(0, PROFILES.size - 1)
        calc.displacementL = PROFILES[profileIndex].displacementL
        calc.calibration = prefs.getFloat("calibration", 1.0f).toDouble()
        manualPrice = prefs.getFloat("price", 1.75f).toDouble()
        autoPrice = prefs.getBoolean("autoPrice", true)
        apiKey = prefs.getString("apiKey", "") ?: ""
        autostart = prefs.getBoolean("autostart", true)
        openOnBoot = prefs.getBoolean("openOnBoot", false)
        overlay = prefs.getBoolean("overlay", false)
        voice = prefs.getBoolean("voice", false)
        record = prefs.getBoolean("record", true)
        tiles = prefs.getString("tiles", null)?.split(',')?.takeIf { it.size == 4 } ?: DEFAULT_TILES
        alarmPrice = prefs.getFloat("alarmPrice", 0f).toDouble()
        tank.tankSizeL = prefs.getFloat("tankSize", 55f).toDouble()
        tank.usedL = prefs.getFloat("tankUsed", 0f).toDouble()
        tank.km = prefs.getFloat("tankKm", 0f).toDouble()
        tank.hasFill = prefs.getBoolean("tankHasFill", false)
        realTrip.restoreState(prefs.getString("tripState", null))
        realTrip.vehicle = profileIndex
        realTrip.checkTimeout(System.currentTimeMillis())?.let { store.append(it) }
        main.postDelayed(ticker, 5000)
        main.postDelayed(priceRefresher, 3000)
        diag.add("App gestartet, Profil ${PROFILES[profileIndex].name}")
    }

    fun addListener(l: EngineListener) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: EngineListener) {
        listeners.remove(l)
    }

    private fun notifySettings() = listeners.forEach { it.onSettingsChanged() }

    // ---------- Settings ----------

    fun saveSettings() {
        calc.displacementL = PROFILES[profileIndex].displacementL
        prefs.edit()
            .putInt("profile", profileIndex)
            .putFloat("calibration", calc.calibration.toFloat())
            .putFloat("price", manualPrice.toFloat())
            .putBoolean("autoPrice", autoPrice)
            .putString("apiKey", apiKey)
            .putBoolean("autostart", autostart)
            .putBoolean("openOnBoot", openOnBoot)
            .putBoolean("overlay", overlay)
            .putBoolean("voice", voice)
            .putBoolean("record", record)
            .putString("tiles", tiles.joinToString(","))
            .putFloat("alarmPrice", alarmPrice.toFloat())
            .putFloat("tankSize", tank.tankSizeL.toFloat())
            .apply()
        notifySettings()
        listeners.forEach { it.onTripChanged() }
    }

    fun setProfile(index: Int) {
        profileIndex = index.coerceIn(0, PROFILES.size - 1)
        realTrip.vehicle = profileIndex
        saveSettings()
    }

    fun saveState() {
        prefs.edit()
            .putString("tripState", realTrip.saveState())
            .putFloat("tankUsed", tank.usedL.toFloat())
            .putFloat("tankKm", tank.km.toFloat())
            .putBoolean("tankHasFill", tank.hasFill)
            .putString("prices", prices.serialize())
            .putString("pricesHourly", hourly.serialize())
            .putString("odo$profileIndex", odometer().toString())
            .apply()
    }

    // ---------- Odometer and maintenance (per vehicle) ----------

    private var odoCache = HashMap<Int, Double>()

    fun odometer(profile: Int = profileIndex): Double =
        odoCache.getOrPut(profile) { prefs.getString("odo$profile", null)?.toDoubleOrNull() ?: 0.0 }

    fun hasOdometer(profile: Int = profileIndex) = prefs.contains("odo$profile") || odoCache.containsKey(profile)

    fun setOdometer(km: Double) {
        odoCache[profileIndex] = km
        prefs.edit().putString("odo$profileIndex", km.toString()).apply()
        listeners.forEach { it.onTripChanged() }
    }

    fun maintenance(): Maintenance = Maintenance.deserialize(prefs.getString("maint$profileIndex", null))

    fun saveMaintenance(m: Maintenance) {
        prefs.edit().putString("maint$profileIndex", m.serialize()).apply()
    }

    private fun maintenanceAdvice(): Advice? {
        if (!hasOdometer()) return null
        val (item, rest) = maintenance().due(odometer()).firstOrNull() ?: return null
        return if (rest < 0) {
            Advice("${item.name} überfällig (${(-rest).toInt()} km)", Level.WARN)
        } else {
            Advice("${item.name} fällig in ${rest.toInt()} km", Level.INFO)
        }
    }

    // ---------- Vehicle recognition ----------

    override fun onVehicle(fingerprint: String) {
        main.post {
            diag.add("Fahrzeug-Kennung: $fingerprint")
            val known = prefs.getInt("vehicle:$fingerprint", -1)
            when {
                known in PROFILES.indices && known != profileIndex -> {
                    setProfile(known)
                    diag.add("Profil automatisch gewechselt: ${PROFILES[known].name}")
                }
                known < 0 -> {
                    prefs.edit().putString("pendingVehicle", fingerprint).apply()
                    listeners.forEach { it.onVehicleUnknown(fingerprint) }
                }
            }
        }
    }

    val pendingVehicle: String? get() = prefs.getString("pendingVehicle", null)

    fun assignVehicle(fingerprint: String, profile: Int) {
        prefs.edit().putInt("vehicle:$fingerprint", profile).remove("pendingVehicle").apply()
        setProfile(profile)
    }

    // ---------- Data sources ----------

    private fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun hasBtPermission() = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT)

    private fun startSource(s: DataSource) {
        source?.shutdown()
        source = s
        connected = false
        lastSampleMs = 0L
        smoothPer100.reset()
        smoothLph.reset()
        if (s is DemoSource) demoTrip = TripTracker()
        battery.reset()
        lambda = null
        recorder.stop()
        startGps()
        s.start()
        notifySettings()
    }

    /** Connects to the saved adapter unless already running. */
    fun start(): StartResult = if (source != null) StartResult.OK else startAdapter()

    @SuppressLint("MissingPermission")
    fun startAdapter(): StartResult {
        if (!hasBtPermission()) {
            setStatus("Bluetooth-Berechtigung fehlt – App öffnen", false)
            return StartResult.NO_PERMISSION
        }
        val bt = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (bt == null) {
            stopSource()
            setStatus("Dieses Gerät hat kein Bluetooth", false)
            return StartResult.NO_BLUETOOTH
        }
        if (!bt.isEnabled) {
            stopSource()
            setStatus("Bluetooth ist aus – einschalten und neu verbinden", false)
            return StartResult.BLUETOOTH_OFF
        }
        val address = prefs.getString("address", null)
        if (address == null) {
            setStatus("Kein Adapter gewählt – „Mehr“ → Adapter", false)
            return StartResult.NO_DEVICE
        }
        startSource(ElmBluetoothSource(bt, address, this, diag))
        return StartResult.OK
    }

    fun setAdapter(address: String) {
        prefs.edit().putString("address", address).apply()
        diag.add("Adapter gewählt: $address")
        stopSource()
        startAdapter()
    }

    fun startDemo() = startSource(DemoSource(this, diag))

    fun stopSource() {
        source?.shutdown()
        source = null
        connected = false
        accel = null
        lambda = null
        if (isDemo) recorder.stop()
        stopGps()
        notifySettings()
    }

    /** Stops everything (notification "Beenden"). */
    fun stopAll() {
        if (!isDemo) realTrip.finish()?.let { tripFinished(it) }
        saveState()
        stopSource()
        setStatus("Beendet", false)
    }

    /** Sends a request to the adapter; false if not connected. */
    fun request(r: Request): Boolean {
        val s = source ?: return false
        if (!connected) return false
        s.request(r)
        return true
    }

    // ---------- 0-100 ----------

    fun startAccel() {
        accel = AccelTimer()
        // fast speed polling only once the car stands still (see process)
        diag.add("0–100-Messung gestartet")
        listeners.forEach { it.onAccel(AccelTimer.State.WAIT_STOP, null) }
    }

    fun cancelAccel() {
        accel = null
        source?.speedOnly = false
    }

    fun bestAccel(): Double? = prefs.getFloat("best0100_$profileIndex", 0f).toDouble().takeIf { it > 0 }

    // ---------- ObdListener (worker thread) ----------

    private fun setStatus(text: String, ok: Boolean) {
        statusText = text
        statusOk = ok
        listeners.forEach { it.onStatus(text, ok) }
    }

    override fun onStatus(text: String, connected: Boolean) {
        main.post {
            this.connected = connected
            setStatus(text, connected)
        }
    }

    override fun onSample(sample: EngineSample) {
        main.post { process(sample) }
    }

    override fun onDtc(result: DtcResult) {
        main.post { listeners.forEach { it.onDtc(result) } }
    }

    override fun onLiveValues(values: List<LiveValue>?, error: String?) {
        main.post { listeners.forEach { it.onLiveValues(values, error) } }
    }

    override fun onAdapterCheck(result: AdapterCheck.Result) {
        main.post { listeners.forEach { it.onAdapterCheck(result) } }
    }

    override fun onReadiness(result: Readiness?, error: String?) {
        main.post { listeners.forEach { it.onReadiness(result, error) } }
    }

    // ---------- Processing ----------

    fun currentPrice(): Double =
        if (autoPrice) prices.weeklyAverage(PriceHistory.epochDay(System.currentTimeMillis())) ?: manualPrice
        else manualPrice

    private fun process(s: EngineSample) {
        val now = System.currentTimeMillis()
        val dt = if (lastSampleMs == 0L) 0.0 else (now - lastSampleMs) / 1000.0
        lastSampleMs = now

        accel?.let { a ->
            val speed = s.speedKmh
            if (speed != null && a.onSpeed(now, speed)) {
                if (a.state == AccelTimer.State.DONE) {
                    val r = a.resultS
                    if (r != null && (bestAccel() == null || r < bestAccel()!!)) {
                        prefs.edit().putFloat("best0100_$profileIndex", r.toFloat()).apply()
                    }
                    diag.add("0–100 gemessen: $r s")
                    source?.speedOnly = false
                    accel = null
                }
                // Fast speed polling only while ready or measuring, so normal driving
                // while waiting for a stop keeps the full set of values.
                if (a.state == AccelTimer.State.READY || a.state == AccelTimer.State.RUNNING) source?.speedOnly = true
                listeners.forEach { it.onAccel(a.state, a.resultS) }
            }
        }

        val lph = calc.litersPerHour(s)
        val fuelCut = calc.isFuelCut(s)
        val wasActive = trip.active
        val finished = trip.update(now, s.rpm, lph, s.speedKmh, dt, currentPrice())
        if (isDemo) {
            finished?.let { listeners.forEach { l -> l.onTripFinished(it) } }
        } else {
            finished?.let { tripFinished(it) }
            if (!wasActive && trip.active) {
                thermostat.reset()
                eco.reset()
            }
        }
        val running = (s.rpm ?: 0.0) >= 300
        if (!isDemo) {
            thermostat.update(dt, s.coolantC, s.speedKmh, running)
            battery.update(dt, s.rpm, s.voltage)
            eco.update(dt, s.rpm, s.speedKmh, s.coolantC)
        }
        lambda?.let { lt -> processLambda(lt, now, s) }

        val gear = Gears.detect(s.speedKmh, s.rpm, Gears.table(profileIndex))
        if (record && trip.active) {
            if (!recorder.active) {
                recorder.start(if (isDemo) "fahrt_demo.csv" else Recordings.fileName(trip.startMs))
            }
            val pos: Pair<Double, Double>? = if (isDemo) {
                demoKm += (s.speedKmh ?: 0.0) * dt / 3600.0
                val a = demoKm / 5.0 * 2 * Math.PI // 5 km loop
                Pair(52.4227 + 0.0072 * kotlin.math.sin(a), 10.7865 + 0.0118 * kotlin.math.cos(a))
            } else {
                lastFix?.takeIf { android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 5_000_000_000L }
                    ?.let { Pair(it.latitude, it.longitude) }
            }
            recorder.add(
                RecRow(
                    now, s.speedKmh, s.rpm, s.mapKpa, s.coolantC, s.iatC, s.voltage, lph, s.throttlePct, gear,
                    pos?.first, pos?.second,
                ),
            )
        } else if (recorder.active && !trip.active) {
            recorder.stop()
        }
        if (!isDemo && dt > 0 && dt <= 10) {
            val km = (s.speedKmh ?: 0.0) * dt / 3600.0
            if (lph != null) tank.add(lph * dt / 3600.0, km)
            odoCache[profileIndex] = odometer() + km
        }

        var value: Double? = null
        var moving = false
        var graphValue = Double.NaN
        if (lph != null) {
            val per100 = calc.litersPer100km(lph, s.speedKmh)
            if (per100 != null) {
                smoothLph.reset()
                value = smoothPer100.next(minOf(per100, 99.9))
                moving = true
                graphValue = value
            } else {
                smoothPer100.reset()
                value = smoothLph.next(lph)
            }
        }
        if (now - lastGraphMs >= 1000) {
            graphData.push(graphValue)
            lastGraphMs = now
        }

        val state = LiveState(
            sample = s,
            value = value,
            moving = moving,
            fuelCut = fuelCut,
            tip = if (fuelCut) Advisor.tip(s, true)
            else Gears.shiftUp(gear, s.rpm, s.mapKpa, s.coolantC, Gears.table(profileIndex).size)
                ?.let { "Tipp: in den $it. Gang schalten" } ?: Advisor.tip(s, false),
            warning = Advisor.warning(s) ?: thermostat.advice() ?: batteryAdvice() ?: maintenanceAdvice(),
            gear = gear,
        )
        state.warning?.let { if (it.level != Level.INFO) speak(it.text) }
        lastLive = state
        listeners.forEach { it.onLive(state) }

        if (++samplesSinceSave >= 40) {
            recorder.flush()
            if (!isDemo) saveState()
            samplesSinceSave = 0
        }
    }

    private fun tripFinished(raw: TripRecord) {
        val r = raw.copy(
            maxCoolant = thermostat.maxCoolant?.toInt() ?: -1,
            eco = eco.score() ?: -1,
        )
        saveChecks()
        lastEcoHints = eco.hints()
        thermostat.reset()
        eco.reset()
        recorder.stop()
        store.append(r)
        saveState()
        diag.add("Fahrt gespeichert: ${r.toCsv()}")
        listeners.forEach { it.onTripFinished(r) }
    }

    fun rangeKm(): Double? = tank.rangeKm(TripStats.summarize(store.load()).avgPer100 ?: 7.0)

    /** Fill-up: returns the suggested calibration factor (or null). */
    fun refuel(liters: Double): Double? {
        val s = tank.refuel(liters, calc.calibration)
        saveState()
        listeners.forEach { it.onTripChanged() }
        return s
    }

    fun setCalibration(f: Double) {
        calc.calibration = f.coerceIn(0.5, 1.5)
        saveSettings()
    }

    // ---------- Vehicle checks ----------

    /** Hints of the last finished drive (eco score). */
    var lastEcoHints: List<String> = emptyList()
        private set

    private fun batteryAdvice(): Advice? {
        val c = battery.chargeV ?: return null
        return when {
            c < 13.2 -> Advice("Lichtmaschine lädt zu wenig (${String.format(Locale.GERMANY, "%.1f", c)} V)", Level.WARN)
            c > 14.8 -> Advice("Ladespannung zu hoch – Regler prüfen", Level.WARN)
            else -> null
        }
    }

    /** Stores the verdicts of the current drive per vehicle, so the check page shows the latest. */
    fun saveChecks() {
        val e = prefs.edit()
        thermostat.verdict()?.let { e.putString("checkThermo$profileIndex", it) }
        battery.verdicts().takeIf { it.isNotEmpty() }?.let { e.putString("checkBatt$profileIndex", it.joinToString("\n")) }
        e.putLong("checkTime$profileIndex", System.currentTimeMillis())
        e.apply()
    }

    /** Current verdicts, falling back to the last saved ones. */
    fun thermostatVerdict(): String? = thermostat.verdict() ?: prefs.getString("checkThermo$profileIndex", null)

    fun batteryVerdicts(): List<String> =
        battery.verdicts().ifEmpty { prefs.getString("checkBatt$profileIndex", null)?.split('\n').orEmpty() }

    fun lambdaVerdict(): String? = prefs.getString("checkLambda$profileIndex", null)

    // ---------- Lambda test ----------

    fun startLambdaTest() {
        val s = source ?: return
        lambda = LambdaTest()
        lambdaStartMs = System.currentTimeMillis()
        s.lambdaTest = true
        diag.add("Lambda-Test gestartet")
    }

    fun cancelLambdaTest() {
        lambda = null
        source?.lambdaTest = false
    }

    private fun processLambda(lt: LambdaTest, now: Long, s: EngineSample) {
        val v = s.o2Volts
        if (v == null) {
            if (now - lambdaStartMs > 8000 && lt.progress(now) == 0.0) {
                cancelLambdaTest()
                listeners.forEach { it.onLambda(0.0, null, "Das Steuergerät liefert keine Lambdaspannung.") }
            }
            return
        }
        lt.add(now, v)
        if (!lt.done(now)) {
            listeners.forEach { it.onLambda(lt.progress(now), null, null) }
            return
        }
        cancelLambdaTest()
        val r = lt.result()
        if (r == null) {
            listeners.forEach { it.onLambda(1.0, null, "Zu wenige Messwerte – Verbindung zu langsam.") }
            return
        }
        diag.add("Lambda-Test: ${r.samples} Werte, ${r.min}–${r.max} V, ${r.switchesPer10s}/10 s")
        if (!isDemo) prefs.edit().putString("checkLambda$profileIndex", r.verdict).apply()
        listeners.forEach { it.onLambda(1.0, r, null) }
    }

    // ---------- Voice ----------

    /** Speaks warnings, each text at most every 10 minutes. */
    private fun speak(text: String) {
        if (!voice) return
        val now = System.currentTimeMillis()
        if (now - (spokenAt[text] ?: 0L) < 10 * 60_000L) return
        spokenAt[text] = now
        val t = tts
        if (t == null) {
            tts = TextToSpeech(ctx) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.GERMANY
                    tts?.speak(text.replace("–", ","), TextToSpeech.QUEUE_ADD, null, "warn")
                }
            }
        } else if (ttsReady) {
            t.speak(text.replace("–", ","), TextToSpeech.QUEUE_ADD, null, "warn")
        }
    }

    fun testVoice() {
        spokenAt.remove("Sprachansagen sind eingeschaltet")
        val was = voice
        voice = true
        speak("Sprachansagen sind eingeschaltet")
        voice = was
    }

    // ---------- Price alarm ----------

    private fun checkPriceAlarm() {
        val best = stations.firstOrNull()
        val today = PriceHistory.epochDay(System.currentTimeMillis())
        if (!Stations.shouldAlert(best, alarmPrice, prefs.getLong("alarmDay", -1), today)) return
        prefs.edit().putLong("alarmDay", today).apply()
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("price", "Preisalarm", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val nav = PendingIntent.getActivity(
            ctx, 2, navigationIntent(best!!), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = String.format(Locale.GERMANY, "%s: E5 %.3f € (%.1f km)", best.brand.ifBlank { best.name }, best.price, best.distKm)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, "price") else android.app.Notification.Builder(ctx)
        val n = b.setSmallIcon(R.drawable.ic_fuel)
            .setContentTitle("Sprit günstig: unter " + String.format(Locale.GERMANY, "%.3f €", alarmPrice))
            .setContentText(text)
            .setContentIntent(nav)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(3, n)
        } catch (e: SecurityException) {
            diag.add("Preisalarm: Benachrichtigung nicht erlaubt")
        }
        speak("Sprit günstig, $text")
    }

    /** Starts navigation to a station (Google Maps or any map app). */
    fun navigationIntent(st: Station): Intent {
        val label = Uri.encode(st.brand.ifBlank { st.name })
        return Intent(Intent.ACTION_VIEW, Uri.parse("geo:${st.lat},${st.lng}?q=${st.lat},${st.lng}($label)"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // ---------- Backup ----------

    fun exportBackup(): String = Backup.export(prefs, store.csv())

    /** Restores settings and logbook; the app must be restarted afterwards. */
    fun importBackup(text: String) {
        stopSource()
        Backup.import(text, prefs, store)
    }

    // ---------- GPS (for the trip map) ----------

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastFix = location
        }

        @Deprecated("needed below API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun hasGpsPermission() = granted(Manifest.permission.ACCESS_FINE_LOCATION)

    /** Called after the location permission was granted. */
    fun ensureGps() = startGps()

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (gpsOn || !record || !hasGpsPermission()) return
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
                gpsOn = true
                diag.add("GPS an")
            } else {
                diag.add("GPS ist ausgeschaltet – Fahrten ohne Karte")
            }
        } catch (e: Exception) {
            diag.add("GPS nicht verfügbar: ${e.message}")
        }
    }

    private fun stopGps() {
        if (!gpsOn) return
        (ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(gpsListener)
        gpsOn = false
        lastFix = null
    }

    // ---------- Fuel price ----------

    @SuppressLint("MissingPermission")
    private fun location(): Pair<Double, Double>? {
        if (granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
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

    /** Fetches the stations nearby (also without automatic price, if a key is set). */
    fun refreshPrice() {
        if (!autoPrice && apiKey.isBlank()) return notifySettings()
        if (apiKey.isBlank()) {
            priceInfo = "kein Tankerkönig-Schlüssel"
            return notifySettings()
        }
        val loc = location()
        if (loc == null) {
            priceInfo = "kein Standort"
            return notifySettings()
        }
        val key = apiKey
        Thread {
            try {
                val list = TankerkoenigClient.fetchStations(key, loc.first, loc.second)
                val avg = PriceHistory.stationAverage(list.filter { it.isOpen }.mapNotNull { it.price })
                    ?: throw IllegalStateException("Keine geöffnete Tankstelle im Umkreis")
                main.post {
                    stations = Stations.cheapest(list)
                    stationsTime = System.currentTimeMillis()
                    listeners.forEach { it.onStations(stations, null) }
                    checkPriceAlarm()
                    val now = System.currentTimeMillis()
                    prices.add(PriceHistory.epochDay(now), avg)
                    hourly.add(Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY), avg)
                    priceInfo = "heute hier " + String.format(Locale.GERMANY, "%.3f €", avg)
                    diag.add("Spritpreis E5: $avg")
                    saveState()
                    notifySettings()
                }
            } catch (e: Exception) {
                main.post {
                    listeners.forEach { it.onStations(null, e.message ?: e.javaClass.simpleName) }
                    priceInfo = "Abruf fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
                    diag.add("Spritpreis-Abruf fehlgeschlagen: ${e.message}")
                    notifySettings()
                }
            }
        }.start()
    }

    fun priceLabel(): String {
        val weekly = prices.weeklyAverage(PriceHistory.epochDay(System.currentTimeMillis()))
        fun f(v: Double) = String.format(Locale.GERMANY, "%.3f €", v)
        return when {
            !autoPrice -> "E5 ${f(manualPrice)} (manuell)"
            weekly != null -> "E5 Ø 7 Tage ${f(weekly)}"
            else -> "E5 ${f(manualPrice)} (manuell)"
        }
    }
}
