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
    /** Consumption now / what you usually use at this speed (1.0 = as usual). */
    val ecoRatio: Double? = null,
    /** Litres more (+) or less (−) than your best drive on this route so far. */
    val ghostDeltaL: Double? = null,
    /** Shift light: lit LEDs and flash. */
    val shiftLeds: Int = 0,
    val shiftFlash: Boolean = false,
)

/** Shown when a drive ends. */
data class TripSummary(
    val record: TripRecord,
    val comparison: String?,
    val ghost: String?,
    val hints: List<String>,
    val achievements: List<Achievement>,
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
    fun onPerf(run: PerfRun) {}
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
    private val smoothPer100 = DisplaySmoother()
    private val smoothLph = DisplaySmoother()
    private var lastSampleMs = 0L
    private var lastGraphMs = 0L
    private var lastSaveMs = 0L
    /** Since when the ECU no longer answers (ignition off) or the adapter is gone. */
    private var ecuSilentSinceMs: Long? = null
    private val chargeWatch = ChargeWatch()
    /** When the OttoScreen reported losing external power. */
    private var powerLostMs: Long? = null
    /** Summary of a trip that was cut off by a power loss, shown once when the screen opens. */
    private var restoredSummary: TripSummary? = null

    fun takeRestoredSummary(): TripSummary? = restoredSummary.also { restoredSummary = null }
    private var source: DataSource? = null
    private var perf: PerfRun? = null
    private var lambda: LambdaTest? = null
    private var lambdaStartMs = 0L

    // Checks for the current drive
    val thermostat = ThermostatMonitor()
    val battery = BatteryMonitor()
    private val eco = EcoScore()
    val idle = IdleMonitor()
    private var ltftSum = 0.0
    private var ltftN = 0
    private var stftSum = 0.0
    private var stftN = 0
    private var tripStartPos: Pair<Double, Double>? = null
    private var tripLastPos: Pair<Double, Double>? = null
    private var tripOdoStart: Double? = null
    private var assistDone = false
    private var greetDone = false
    private var lastDtcCount = -1
    /** Last successful reading of the fault memory (this app session). */
    var lastDtc: DtcResult? = null
        private set
    private var ghost: GhostCurve? = null
    private var ghostChecked = false
    private var ghostBestPer100: Double? = null
    var dtcHistory = DtcHistory.deserialize(prefs.getString("dtcHistory", null))
        private set
    private var ecoBase = EcoBaseline.deserialize(prefs.getString("ecoBase0", null))
    /** Fuel correction per load range, kept per vehicle across trips. */
    var mixture = MixtureMap.deserialize(prefs.getString("mixture0", null))
        private set
    private val coolantCheck = CoolantSensorCheck()
    private val fan = FanCheck()
    private val misfire = MisfireWatch()
    var speedo = SpeedoCheck.deserialize(prefs.getString("speedo0", null))
        private set
    /** Correction of the car's speed signal (1.0 = none), e.g. after GPS comparison. */
    var speedFactor = prefs.getFloat("speedFactor0", 1f).toDouble()
        private set
    private var lastCrankSeen: Double? = null

    fun fanFinding(): String? = fan.finding()?.text() ?: prefs.getString("checkFan$profileIndex", null)

    fun misfireFinding(): Finding? {
        val rates = MisfireWatch.deserialize(prefs.getString("misfire$profileIndex", null)) + listOfNotNull(misfire.rate())
        return MisfireWatch.finding(rates.takeLast(10), mixture.finding())
    }

    fun coldStart(): ColdStart? = ColdStart.deserialize(prefs.getString("coldStart$profileIndex", null))

    fun forecastMinC(): Double? =
        prefs.getFloat("forecastMin", Float.NaN).toDouble().takeIf { !it.isNaN() && System.currentTimeMillis() - prefs.getLong("forecastMs", 0) < 86_400_000 }

    fun winterFinding(): Finding? = WinterStart.finding(coldStart(), forecastMinC())

    /** Takes over the GPS comparison: kilometres and l/100 km follow GPS from now on. */
    fun applySpeedCorrection() {
        speedFactor = 1.0 / speedo.ratio
        prefs.edit().putFloat("speedFactor$profileIndex", speedFactor.toFloat()).apply()
        diag.add("Tacho-Korrektur übernommen: Faktor $speedFactor")
    }

    fun resetSpeedCorrection() {
        speedFactor = 1.0
        speedo = SpeedoCheck()
        prefs.edit().putFloat("speedFactor$profileIndex", 1f).remove("speedo$profileIndex").apply()
    }

    /** Outside temperature for the thermostat check, with its source and time. */
    @Volatile var outsideC: Double? = null
        private set
    private var outsideSrc = ""
    private var outsideMs = 0L

    private fun setOutside(t: Double, src: String) {
        outsideC = t
        outsideSrc = src
        outsideMs = System.currentTimeMillis()
        thermostat.outsideC = t
        diag.add("Außentemperatur ${String.format(Locale.GERMANY, "%.1f", t)} °C ($src)")
    }

    /** Current temperature from the internet, at most every 30 minutes. */
    private fun refreshOutside() {
        if (System.currentTimeMillis() - outsideMs < 30 * 60_000 && outsideSrc == "Internet") return
        val loc = location() ?: return
        Thread {
            try {
                val t = WeatherClient.currentTemp(loc.first, loc.second) ?: return@Thread
                main.post { setOutside(t, "Internet") }
            } catch (_: Exception) {
            }
        }.start()
    }

    /** Coldest temperature of the next days (for the winter start forecast), at most every 6 hours. */
    private fun refreshWeather() {
        refreshOutside()
        if (System.currentTimeMillis() - prefs.getLong("forecastMs", 0) < 6 * 3_600_000L) return
        if (coldStart() == null) return // nothing to forecast yet
        val loc = location() ?: return
        Thread {
            try {
                val t = WeatherClient.minTempNext3Days(loc.first, loc.second) ?: return@Thread
                main.post {
                    prefs.edit().putFloat("forecastMin", t.toFloat()).putLong("forecastMs", System.currentTimeMillis()).apply()
                    diag.add("Wettervorhersage: tiefste Temperatur $t °C")
                    winterFinding()?.takeIf { it.severity == Severity.WARN }?.let {
                        notify(7, "winter", "Winterstart", it.title, "Batterie vor dem Frost prüfen oder laden.", null)
                    }
                }
            } catch (e: Exception) {
                main.post { diag.add("Wettervorhersage fehlgeschlagen: ${e.message}") }
            }
        }.start()
    }

    fun resetMixture() {
        mixture.reset()
        prefs.edit().putString("mixture$profileIndex", mixture.serialize()).apply()
    }

    /** Result of the coolant sensor/thermostat check of the last real trip. */
    fun coolantFinding(): String? = prefs.getString("checkG62$profileIndex", null)
    val metaFile = File(ctx.filesDir, "fahrten_details.csv")

    /** Summary of the last finished drive (for the dialog). */
    var lastSummary: TripSummary? = null
        private set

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
    /** Monthly fuel budget in €, 0 = off. */
    var budget = 0.0
    var greet = false
    /** Tank assistant below this range in km, 0 = off. */
    var tankAssistKm = 80
    /** 0 = automatic (sun), 1 = always, 2 = never. */
    var nightMode = 0
    var shiftLight = false
    /** Live warnings "Gemisch mager/fett" (lambda / mixture); off unless switched on. */
    var mixtureWarnings = false
    var shiftRpm = 3000
    var massKg = 1330
    var adapterType = AdapterType.CLASSIC
    var wifiHost = WifiLink.DEFAULT

    /** Set by the screen: the floating display is only shown while the app is not visible. */
    var activityVisible = false
        set(v) {
            field = v
            notifySettings()
        }

    val isDemo get() = source is DemoSource
    val trip: TripTracker get() = if (isDemo) demoTrip else realTrip
    val isRunning get() = source != null
    val perfRun get() = perf

    private val ticker = object : Runnable {
        override fun run() {
            if (!isDemo) {
                val now = System.currentTimeMillis()
                // Watchdog: a worker that has not talked to the adapter for a minute is stuck
                source?.takeIf { it.running && now - it.lastActivityMs > 60_000 }?.let {
                    it.lastActivityMs = now
                    it.kick("seit über 60 s keine Antwort vom Adapter")
                }
                // Ignition off ends a trip much sooner than an engine merely switched off
                val timeout = when {
                    powerLostMs != null -> 15_000L
                    ecuSilentSinceMs != null -> 45_000L
                    else -> null
                }
                (if (timeout != null) realTrip.checkTimeout(now, timeout) else realTrip.checkTimeout(now))
                    ?.let { tripFinished(it) }
            }
            listeners.forEach { it.onTripChanged() }
            main.postDelayed(this, 5000)
        }
    }

    private val priceRefresher = object : Runnable {
        override fun run() {
            refreshPrice()
            refreshWeather()
            telegram.flush()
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
        budget = prefs.getFloat("budget", 0f).toDouble()
        greet = prefs.getBoolean("greet", false)
        tankAssistKm = prefs.getInt("tankAssist", 80)
        nightMode = prefs.getInt("nightMode", 0)
        shiftLight = prefs.getBoolean("shiftLight", false)
        mixtureWarnings = prefs.getBoolean("mixtureWarnings", false)
        shiftRpm = prefs.getInt("shiftRpm", 3000)
        massKg = prefs.getInt("massKg", 1330)
        adapterType = AdapterType.entries.getOrElse(prefs.getInt("adapterType", 0)) { AdapterType.CLASSIC }
        wifiHost = prefs.getString("wifiHost", WifiLink.DEFAULT) ?: WifiLink.DEFAULT
        ecoBase = EcoBaseline.deserialize(prefs.getString("ecoBase$profileIndex", null))
        mixture = MixtureMap.deserialize(prefs.getString("mixture$profileIndex", null))
        speedo = SpeedoCheck.deserialize(prefs.getString("speedo$profileIndex", null))
        speedFactor = prefs.getFloat("speedFactor$profileIndex", 1f).toDouble()
        tank.tankSizeL = prefs.getFloat("tankSize", 55f).toDouble()
        tank.usedL = prefs.getFloat("tankUsed", 0f).toDouble()
        tank.km = prefs.getFloat("tankKm", 0f).toDouble()
        tank.hasFill = prefs.getBoolean("tankHasFill", false)
        tank.exact = prefs.getBoolean("tankExact", true)
        realTrip.restoreState(prefs.getString("tripState", null))
        realTrip.vehicle = profileIndex
        diag.attach(File(ctx.filesDir, "diagnose.log"))
        diag.add("App gestartet")
        installCrashLogger()
        startHangMonitor()
        realTrip.checkTimeout(System.currentTimeMillis())?.let {
            // The OttoScreen lost power before the trip could end: finish it now, with
            // the counters saved during the drive, once the engine is fully set up.
            val extras = prefs.getString("tripExtras", null)
            main.post {
                restoreTripExtras(extras)
                diag.add("Fahrt vom letzten Mal nachträglich abgeschlossen")
                tripFinished(it, File(recorder.dir, Recordings.fileName(it.startMs)))
                restoredSummary = lastSummary?.takeIf { s -> s.record.km >= 0.5 }
            }
        }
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
            .putFloat("budget", budget.toFloat())
            .putBoolean("greet", greet)
            .putInt("tankAssist", tankAssistKm)
            .putInt("nightMode", nightMode)
            .putBoolean("shiftLight", shiftLight)
            .putBoolean("mixtureWarnings", mixtureWarnings)
            .putInt("shiftRpm", shiftRpm)
            .putInt("massKg", massKg)
            .putInt("adapterType", adapterType.ordinal)
            .putString("wifiHost", wifiHost)
            .putFloat("tankSize", tank.tankSizeL.toFloat())
            .apply()
        notifySettings()
        listeners.forEach { it.onTripChanged() }
    }

    fun setProfile(index: Int) {
        prefs.edit().putString("ecoBase$profileIndex", ecoBase.serialize())
            .putString("mixture$profileIndex", mixture.serialize())
            .putString("speedo$profileIndex", speedo.serialize()).apply()
        profileIndex = index.coerceIn(0, PROFILES.size - 1)
        speedo = SpeedoCheck.deserialize(prefs.getString("speedo$profileIndex", null))
        speedFactor = prefs.getFloat("speedFactor$profileIndex", 1f).toDouble()
        ecoBase = EcoBaseline.deserialize(prefs.getString("ecoBase$profileIndex", null))
        mixture = MixtureMap.deserialize(prefs.getString("mixture$profileIndex", null))
        realTrip.vehicle = profileIndex
        saveSettings()
    }

    fun saveState() {
        prefs.edit()
            .putString("tripState", realTrip.saveState())
            .putString("tripExtras", tripExtras())
            .putString("mixture$profileIndex", mixture.serialize())
            .putString("speedo$profileIndex", speedo.serialize())
            .putFloat("tankUsed", tank.usedL.toFloat())
            .putFloat("tankKm", tank.km.toFloat())
            .putBoolean("tankHasFill", tank.hasFill)
            .putBoolean("tankExact", tank.exact)
            .putString("prices", prices.serialize())
            .putString("pricesHourly", hourly.serialize())
            .putString("odo$profileIndex", odometer().toString())
            .putString("ecoBase$profileIndex", ecoBase.serialize())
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

    /** A part was replaced: forget the old measurements for it and note it with date and km. */
    fun partReplaced(part: ReplacedPart) {
        val e = prefs.edit()
        part.prefKeys.forEach { e.remove(it + profileIndex) }
        val entry = "${System.currentTimeMillis()}|${part.label}|${odometer().toInt()}"
        val old = prefs.getString("parts$profileIndex", "") ?: ""
        e.putString("parts$profileIndex", (listOf(entry) + old.split('\n').filter { it.isNotBlank() }).take(30).joinToString("\n"))
        e.apply()
        when (part) {
            ReplacedPart.COOLANT_SENSOR, ReplacedPart.THERMOSTAT -> {
                thermostat.reset()
                coolantCheck.reset()
                fan.reset()
            }
            ReplacedPart.BATTERY -> battery.reset()
            ReplacedPart.LAMBDA -> {}
            ReplacedPart.IGNITION -> {
                misfire.reset()
                idle.reset()
                val m = maintenance()
                m.items.firstOrNull { it.id == "spark" }?.lastDoneKm = odometer()
                saveMaintenance(m)
            }
        }
        diag.add("Teil getauscht: ${part.label} bei ${odometer().toInt()} km – alte Messwerte dazu verworfen")
        listeners.forEach { it.onTripChanged() }
    }

    /** Replaced parts, newest first: (time, name, km). */
    fun replacedParts(): List<Triple<Long, String, Int>> =
        (prefs.getString("parts$profileIndex", "") ?: "").split('\n').mapNotNull { l ->
            val p = l.split('|')
            if (p.size == 3) Triple(p[0].toLongOrNull() ?: return@mapNotNull null, p[1], p[2].toIntOrNull() ?: 0) else null
        }

    fun maintenance(): Maintenance = Maintenance.deserialize(prefs.getString("maint$profileIndex", null))

    fun saveMaintenance(m: Maintenance) {
        prefs.edit().putString("maint$profileIndex", m.serialize()).apply()
    }

    /** Oil change: (effective km, real km, interval) since the last change, null if never set. */
    fun oilWear(): Triple<Double, Double, Int>? {
        val since = prefs.getLong("oilDoneMs$profileIndex", 0L).takeIf { it > 0 } ?: return null
        val item = maintenance().items.firstOrNull { it.id == "oil" } ?: return null
        val (eff, real) = OilWear.since(store.load(), since, profileIndex)
        return Triple(eff, real, item.intervalKm)
    }

    fun markOilChanged() {
        prefs.edit().putLong("oilDoneMs$profileIndex", System.currentTimeMillis()).apply()
    }

    fun hu(): Pair<Int, Int>? = Hu.parse(prefs.getString("hu$profileIndex", "") ?: "")

    fun setHu(text: String) {
        prefs.edit().putString("hu$profileIndex", text.trim()).apply()
    }

    fun huText(): String = prefs.getString("hu$profileIndex", "") ?: ""

    private var monthCostCache: Pair<Long, Double>? = null

    /** Fuel cost of the current month (cached for a minute). */
    fun monthCost(): Double {
        val now = System.currentTimeMillis()
        monthCostCache?.let { if (now - it.first < 60_000) return it.second }
        val c = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
        }.timeInMillis
        val v = store.load().filter { it.startMs >= c }.sumOf { it.cost } + (if (realTrip.active) realTrip.cost else 0.0)
        monthCostCache = now to v
        return v
    }

    private var maintCache: Pair<Long, Advice?>? = null

    /** The maintenance hints read the logbook, so they are evaluated at most every 30 s. */
    private fun maintenanceAdviceCached(now: Long): Advice? {
        maintCache?.let { if (now - it.first in 0..30_000) return it.second }
        val a = maintenanceAdvice()
        maintCache = now to a
        return a
    }

    private fun maintenanceAdvice(): Advice? {
        oilWear()?.let { (eff, real, interval) ->
            if (eff >= interval) return Advice("Ölwechsel fällig (${eff.toInt()} km Belastung, ${real.toInt()} km gefahren)", Level.WARN)
        }
        hu()?.let { (m, y) -> Hu.advice(m, y, System.currentTimeMillis())?.let { return it } }
        Budget.advice(monthCost(), budget)?.let { return it }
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
        if (adapterType == AdapterType.WIFI) {
            val host = wifiHost
            startSource(ElmSource("WLAN $host", { WifiLink.open(ctx, host, diag) }, this, diag, prefs.getString("protocol", null)))
            return StartResult.OK
        }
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
        val address = prefs.getString(if (adapterType == AdapterType.BLE) "bleAddress" else "address", null)
        if (address == null) {
            setStatus("Kein Adapter gewählt – „Mehr“ → Adapter", false)
            return StartResult.NO_DEVICE
        }
        startSource(
            if (adapterType == AdapterType.BLE) ElmSource("BLE $address", { BleLink.open(ctx, bt, address, diag) }, this, diag, prefs.getString("protocol", null))
            else ElmSource(address, { ClassicLink.open(bt, address, diag) }, this, diag, prefs.getString("protocol", null)),
        )
        return StartResult.OK
    }

    fun setAdapter(address: String, type: AdapterType = AdapterType.CLASSIC) {
        adapterType = type
        prefs.edit().putString(if (type == AdapterType.BLE) "bleAddress" else "address", address)
            .putInt("adapterType", type.ordinal).apply()
        diag.add("Adapter gewählt: ${type.label} $address")
        stopSource()
        startAdapter()
    }

    fun setWifiAdapter(hostPort: String) {
        adapterType = AdapterType.WIFI
        wifiHost = hostPort.trim().ifEmpty { WifiLink.DEFAULT }
        prefs.edit().putString("wifiHost", wifiHost).putInt("adapterType", AdapterType.WIFI.ordinal).apply()
        diag.add("WLAN-Adapter gewählt: $wifiHost")
        stopSource()
        startAdapter()
    }

    fun startDemo() = startSource(DemoSource(this, diag))

    fun stopSource() {
        source?.shutdown()
        source = null
        connected = false
        perf = null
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

    // ---------- Performance runs ----------

    fun startPerf(mode: PerfMode) {
        perf = PerfRun(mode, massKg.toDouble())
        diag.add("Messung gestartet: ${mode.label}")
        listeners.forEach { it.onPerf(perf!!) }
    }

    fun cancelPerf() {
        perf = null
        source?.speedOnly = false
    }

    fun bestPerf(mode: PerfMode): Double? {
        val v = prefs.getFloat("best_${mode.name}_$profileIndex", 0f).toDouble().takeIf { it > 0 }
        return if (mode == PerfMode.ZERO_100) v ?: prefs.getFloat("best0100_$profileIndex", 0f).toDouble().takeIf { it > 0 } else v
    }

    fun bestPower(): Double? = prefs.getFloat("bestPs_$profileIndex", 0f).toDouble().takeIf { it > 0 }

    // ---------- ObdListener (worker thread) ----------

    private fun setStatus(text: String, ok: Boolean) {
        statusText = text
        statusOk = ok
        listeners.forEach { it.onStatus(text, ok) }
    }

    override fun onStatus(text: String, connected: Boolean) {
        main.post {
            this.connected = connected
            if (!connected && ecuSilentSinceMs == null) ecuSilentSinceMs = System.currentTimeMillis()
            setStatus(text, connected)
        }
    }

    override fun onSample(sample: EngineSample) {
        main.post { process(sample) }
    }

    override fun onDtc(result: DtcResult) {
        main.post {
            if (result.error == null) lastDtc = result
            if (result.error == null && !isDemo) {
                val codes = result.stored + result.pending
                val fresh = dtcHistory.record(codes, System.currentTimeMillis(), odometer(), result.freeze)
                prefs.edit().putString("dtcHistory", dtcHistory.serialize()).apply()
                if (fresh.isNotEmpty()) {
                    val t = fresh.joinToString(", ") { "$it ${DtcInfo.describe(it)}" }
                    diag.add("Neue Fehler: $t")
                    telegramWarning("Neuer Fehler gespeichert: $t")
                    speak("Neuer Fehler gespeichert: ${fresh.joinToString(", ")}")
                }
            }
            listeners.forEach { it.onDtc(result) }
        }
    }

    override fun onLiveValues(values: List<LiveValue>?, error: String?) {
        main.post { listeners.forEach { it.onLiveValues(values, error) } }
    }

    override fun onAdapterCheck(result: AdapterCheck.Result) {
        main.post { listeners.forEach { it.onAdapterCheck(result) } }
    }

    override fun onProtocol(protocol: String) {
        prefs.edit().putString("protocol", protocol).apply()
    }

    override fun onReadiness(result: Readiness?, error: String?) {
        main.post { listeners.forEach { it.onReadiness(result, error) } }
    }

    // ---------- Processing ----------

    fun currentPrice(): Double =
        if (autoPrice) prices.weeklyAverage(PriceHistory.epochDay(System.currentTimeMillis())) ?: manualPrice
        else manualPrice

    private fun process(raw: EngineSample) {
        // Speed signal corrected by the GPS comparison (if taken over)
        val s = if (speedFactor != 1.0 && raw.speedKmh != null) raw.copy(speedKmh = raw.speedKmh * speedFactor) else raw
        val now = System.currentTimeMillis()
        val dt = if (lastSampleMs == 0L) 0.0 else (now - lastSampleMs) / 1000.0
        lastSampleMs = now
        ecuSilentSinceMs = if (s.rpm == null) ecuSilentSinceMs ?: now else null

        perf?.let { a ->
            val speed = s.speedKmh
            if (speed != null && a.onSpeed(now, speed)) {
                if (a.state == PerfRun.State.DONE) {
                    val r = a.resultS
                    val best = bestPerf(a.mode)
                    val e = prefs.edit()
                    if (r != null && !isDemo && (best == null || r < best)) e.putFloat("best_${a.mode.name}_$profileIndex", r.toFloat())
                    val ps = a.maxPowerPs
                    if (ps != null && !isDemo && ps > (bestPower() ?: 0.0)) e.putFloat("bestPs_$profileIndex", ps.toFloat())
                    e.apply()
                    diag.add("${a.mode.label} gemessen: $r s, ca. ${ps?.toInt()} PS")
                    source?.speedOnly = false
                    perf = null
                }
                // Fast speed polling only while ready or measuring, so normal driving
                // while waiting keeps the full set of values.
                source?.speedOnly = a.state == PerfRun.State.READY || a.state == PerfRun.State.RUNNING
                listeners.forEach { it.onPerf(a) }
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
            if (!wasActive && trip.active) tripStarted()
        }
        val running = (s.rpm ?: 0.0) >= 300
        if (!isDemo) {
            // Without internet: the intake air of a cold engine is about the outside temperature.
            val iat = s.iatC
            val cool = s.coolantC
            if (iat != null && cool != null && cool < 40 && System.currentTimeMillis() - outsideMs > 3 * 3_600_000L) {
                setOutside(iat, "Ansaugluft beim Kaltstart")
            }
            thermostat.outsideC = outsideC
            thermostat.update(dt, s.coolantC, s.speedKmh, running)
            battery.update(dt, s.rpm, s.voltage)
            eco.update(dt, s.rpm, s.speedKmh, s.coolantC)
            idle.update(s.rpm, s.speedKmh, s.coolantC)
            mixture.add(dt, s.rpm, s.speedKmh, s.mapKpa, s.throttlePct, s.stftPct, s.ltftPct, s.fuelStatus, s.coolantC)
            if (trip.active) coolantCheck.update(dt, s.coolantC, s.iatC, s.speedKmh)
            if (fan.update(s.coolantC, s.speedKmh, s.rpm)) {
                diag.add("Kühlwasser über ${FanCheck.ALARM_C} °C im Stand – Lüfter?")
                speak("Achtung, Kühlwasser sehr heiß. Motor abstellen und Kühlerlüfter prüfen.", force = true)
            }
            misfire.update(dt, s.rpm, s.speedKmh, s.coolantC)
            val gps = lastFix?.takeIf {
                android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 2_000_000_000L &&
                    it.hasSpeed() && it.hasAccuracy() && it.accuracy < 20
            }
            speedo.add(dt, raw.speedKmh, gps?.let { it.speed * 3.6 })
            battery.crankMinV?.let { crank ->
                if (crank != lastCrankSeen) {
                    lastCrankSeen = crank
                    val rest = battery.restV
                    val iat = s.iatC
                    val cool = s.coolantC
                    // Only a cold-soaked engine tells the outside temperature (intake air ≈ coolant)
                    if (rest != null && iat != null && cool != null && kotlin.math.abs(cool - iat) <= 8) {
                        prefs.edit().putString("coldStart$profileIndex", ColdStart(now, rest, crank, iat).serialize()).apply()
                        diag.add("Kaltstart gemessen: Ruhe $rest V, Anlassen $crank V bei $iat °C")
                    }
                }
            }
            if ((s.coolantC ?: 0.0) >= 80 && s.fuelStatus == 2) {
                s.ltftPct?.let { ltftSum += it; ltftN++ }
                s.stftPct?.let { stftSum += it; stftN++ }
            }
            checkNewFaults(s)
        }
        lambda?.let { lt -> processLambda(lt, now, s) }

        val gear = Gears.detect(s.speedKmh, s.rpm, Gears.table(profileIndex))
        val pos: Pair<Double, Double>? = if (isDemo) {
            demoKm += (s.speedKmh ?: 0.0) * dt.coerceAtMost(10.0) / 3600.0
            val a = demoKm / 5.0 * 2 * Math.PI // 5 km loop
            Pair(52.4227 + 0.0072 * kotlin.math.sin(a), 10.7865 + 0.0118 * kotlin.math.cos(a))
        } else {
            lastFix?.takeIf { android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 5_000_000_000L }
                ?.let { Pair(it.latitude, it.longitude) }
        }
        if (trip.active && pos != null) {
            if (tripStartPos == null) tripStartPos = pos
            tripLastPos = pos
        }
        if (trip.active && !isDemo && !ghostChecked && tripStartPos != null) {
            ghostChecked = true
            loadGhost(tripStartPos!!)
        }
        if (record && trip.active) {
            if (!recorder.active) {
                recorder.start(if (isDemo) "fahrt_demo.csv" else Recordings.fileName(trip.startMs))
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
                value = smoothPer100.next(minOf(per100, 99.9), dt)
                moving = true
                graphValue = value
            } else {
                smoothPer100.reset()
                value = smoothLph.next(lph, dt)
            }
        }
        if (now - lastGraphMs >= 1000) {
            graphData.push(graphValue)
            lastGraphMs = now
        }
        var ecoRatio: Double? = null
        if (moving && lph != null && !fuelCut) {
            val per100 = calc.litersPer100km(lph, s.speedKmh)
            ecoRatio = ecoBase.ratio(s.speedKmh, per100)
            if (!isDemo) ecoBase.update(s.speedKmh, per100)
        }
        val ghostDelta = ghost?.let { g -> if (trip.active) g.litersAt(trip.km)?.let { trip.liters - it } else null }
        val (leds, flash) = if (shiftLight) ShiftLight.leds(s.rpm, shiftRpm) else (0 to false)
        if (trip.active && !isDemo) {
            if (!greetDone && greet && (s.rpm ?: 0.0) >= 300) {
                greetDone = true
                greeting()
            }
            if (!assistDone && tankAssistKm > 0) {
                val range = rangeKm()
                if (range != null && range < tankAssistKm) {
                    assistDone = true
                    tankAssistant(range)
                }
            }
        }

        val state = LiveState(
            sample = s,
            value = value,
            moving = moving,
            fuelCut = fuelCut,
            tip = if (fuelCut) Advisor.tip(s, true)
            else Gears.shiftUp(gear, s.rpm, s.mapKpa, s.coolantC, Gears.table(profileIndex).size)
                ?.let { "Tipp: in den $it. Gang schalten" } ?: Advisor.tip(s, false),
            warning = Advisor.warning(s, chargeWatch.update(s.rpm, s.voltage, now), mixtureWarnings) ?: thermostat.advice() ?: batteryAdvice() ?: maintenanceAdviceCached(now),
            gear = gear,
            ecoRatio = ecoRatio,
            ghostDeltaL = ghostDelta,
            shiftLeds = leds,
            shiftFlash = flash,
        )
        state.warning?.let {
            if (it.level != Level.INFO) speak(it.text)
            if (it.level == Level.ALARM) telegramWarning(it.text)
        }
        lastLive = state
        listeners.forEach { it.onLive(state) }

        // Save often: the OttoScreen may lose power the moment the key is pulled
        if (now - lastSaveMs >= 5000) {
            recorder.flush()
            if (!isDemo) saveState()
            lastSaveMs = now
        }
    }

    private fun tripStarted() {
        thermostat.reset()
        eco.reset()
        idle.reset()
        ltftSum = 0.0; ltftN = 0; stftSum = 0.0; stftN = 0
        tripStartPos = null
        tripLastPos = null
        tripOdoStart = if (hasOdometer()) odometer() else null
        assistDone = false
        greetDone = false
        ghost = null
        ghostChecked = false
        ghostBestPer100 = null
    }

    /** Writes crashes into the diagnostic log (it survives the restart), then lets Android handle them. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                diag.add("ABSTURZ in ${t.name}: $e")
                e.stackTrace.take(15).forEach { diag.add("    bei $it") }
                e.cause?.let { diag.add("    Ursache: $it") }
                diag.flush()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    /**
     * Notices when the screen freezes: pings the main thread every second. If it does not
     * answer for 4 s, the diagnostic log gets where it is stuck, and later how long it took.
     */
    private fun startHangMonitor() {
        val pong = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        Thread({
            var hangingSince = 0L
            while (true) {
                main.post { pong.set(System.currentTimeMillis()) }
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                val now = System.currentTimeMillis()
                val lag = now - pong.get()
                if (lag > 4000 && hangingSince == 0L) {
                    hangingSince = pong.get()
                    diag.add("Oberfläche hängt seit ${lag / 1000} s, gerade bei:")
                    Looper.getMainLooper().thread.stackTrace.take(15).forEach { diag.add("    bei $it") }
                    diag.flush()
                } else if (lag < 1500 && hangingSince != 0L) {
                    diag.add("Oberfläche wieder frei nach ${(now - hangingSince) / 1000} s")
                    hangingSince = 0L
                }
            }
        }, "hang-monitor").apply { isDaemon = true }.start()
    }

    /** Counters of the running trip that a power loss would otherwise wipe out. */
    private fun tripExtras(): String = listOf(
        thermostat.maxCoolant?.toString() ?: "", ltftSum, ltftN, stftSum, stftN, eco.serialize(),
    ).joinToString("|")

    private fun restoreTripExtras(s: String?) {
        val p = s?.split('|')?.takeIf { it.size == 6 } ?: return
        try {
            thermostat.restoreMax(p[0].toDoubleOrNull())
            ltftSum = p[1].toDouble(); ltftN = p[2].toInt()
            stftSum = p[3].toDouble(); stftN = p[4].toInt()
            eco.restore(p[5])
        } catch (e: NumberFormatException) {
        }
    }

    /**
     * Android power events from the service. Saves everything at once and, when the
     * OttoScreen loses power, ends the trip quickly instead of after two minutes.
     */
    fun onPowerEvent(action: String) {
        diag.add("Gerät: $action")
        when (action) {
            android.content.Intent.ACTION_POWER_DISCONNECTED -> powerLostMs = System.currentTimeMillis()
            android.content.Intent.ACTION_POWER_CONNECTED -> powerLostMs = null
        }
        if (!isDemo) {
            if (action == android.content.Intent.ACTION_SHUTDOWN) realTrip.finish()?.let { tripFinished(it) }
            saveState()
        }
        recorder.flush()
        diag.flush()
    }

    private fun tripFinished(raw: TripRecord, recording: File? = null) {
        val r = raw.copy(
            maxCoolant = thermostat.maxCoolant?.toInt() ?: -1,
            eco = eco.score() ?: -1,
        )
        val before = store.load()
        saveChecks()
        lastEcoHints = eco.hints()
        // Engine health of this drive
        val health = HealthEntry(
            r.startMs, odometer(),
            if (ltftN >= 30) ltftSum / ltftN else null,
            if (stftN >= 30) stftSum / stftN else null,
            thermostat.warmupS?.let { it / 60.0 },
            battery.chargeV, battery.restV,
            idle.result()?.first, idle.result()?.second,
        )
        if (listOf(health.ltft, health.warmupMin, health.chargeV, health.restV, health.idleRpm).any { it != null }) {
            healthFile().appendText(health.toCsv() + "\n")
        }
        idle.verdict()?.let { prefs.edit().putString("checkIdle$profileIndex", it).apply() }
        coolantCheck.finding()?.let { f ->
            prefs.edit().putString("checkG62$profileIndex", f.text()).apply()
            if (f.severity == Severity.WARN) diag.add("Temperatur-Check: ${f.title}")
        }
        coolantCheck.reset()
        fan.finding()?.let { prefs.edit().putString("checkFan$profileIndex", it.text()).apply() }
        fan.reset()
        misfire.rate()?.let { r ->
            val rates = (MisfireWatch.deserialize(prefs.getString("misfire$profileIndex", null)) + r).takeLast(10)
            prefs.edit().putString("misfire$profileIndex", MisfireWatch.serialize(rates)).apply()
        }
        misfire.reset()
        // Details for the logbook
        val meta = TripMeta(
            r.startMs,
            odoStart = tripOdoStart, odoEnd = if (hasOdometer()) odometer() else null,
            sLat = tripStartPos?.first, sLng = tripStartPos?.second,
            eLat = tripLastPos?.first, eLng = tripLastPos?.second,
        )
        saveMeta(meta)
        geocode(meta)
        // Comparison and ghost
        val allKm = before.sumOf { it.km }
        val usual = if (allKm >= 30) before.sumOf { it.liters } / allKm * 100 else null
        val comparison = Coach.compare(r.avgPer100, usual)
        val ghostText = ghost?.let { g ->
            val d = g.litersAt(r.km)?.let { r.liters - it }
            if (d == null || r.km < g.totalKm * 0.8) null
            else if (d < 0) String.format(Locale.GERMANY, "Neuer Bestwert auf dieser Strecke: %.2f l weniger als bisher", -d)
            else String.format(Locale.GERMANY, "%.2f l mehr als deine beste Fahrt auf dieser Strecke", d)
        }
        thermostat.reset()
        eco.reset()
        idle.reset()
        ghost = null
        val recFile = recording ?: recorder.file
        recorder.stop()
        store.append(r)
        saveState()
        diag.add("Fahrt gespeichert: ${r.toCsv()}")
        val newAch = newAchievements(before + r)
        lastSummary = TripSummary(r, comparison, ghostText, lastEcoHints, newAch)
        autoBackup()
        exportTripFiles(recFile, r.startMs)
        if (!activityVisible && r.km >= 0.5) notifyTripEnd(lastSummary!!)
        listeners.forEach { it.onTripFinished(r) }
    }

    // ---------- Engine health, faults, logbook details ----------

    fun healthFile(profile: Int = profileIndex) = File(ctx.filesDir, "gesundheit_$profile.csv")

    fun health(profile: Int = profileIndex): List<HealthEntry> =
        healthFile(profile).takeIf { it.exists() }?.readLines()?.mapNotNull { HealthEntry.fromCsv(it) }.orEmpty()

    fun idleVerdict(): String? = idle.verdict() ?: prefs.getString("checkIdle$profileIndex", null)

    private fun checkNewFaults(s: EngineSample) {
        val n = s.dtcCount ?: return
        if (lastDtcCount >= 0 && n > lastDtcCount) {
            diag.add("Neuer Fehler gemeldet ($lastDtcCount → $n), lese Fehlerspeicher")
            request(Request.READ_DTC)
        }
        lastDtcCount = n
    }

    fun clearDtcHistory() {
        dtcHistory = DtcHistory()
        prefs.edit().remove("dtcHistory").apply()
    }

    fun metas(): Map<Long, TripMeta> =
        metaFile.takeIf { it.exists() }?.readLines()?.mapNotNull { TripMeta.fromCsv(it) }?.associateBy { it.startMs }.orEmpty()

    @Synchronized
    fun saveMeta(m: TripMeta) {
        val all = LinkedHashMap(metas())
        val old = all[m.startMs]
        all[m.startMs] = if (old == null) m else m.copy(
            category = if (m.category != 0 || m.purpose.isNotEmpty()) m.category else old.category,
            purpose = m.purpose.ifEmpty { old.purpose },
            startAddr = m.startAddr.ifEmpty { old.startAddr },
            endAddr = m.endAddr.ifEmpty { old.endAddr },
            odoStart = m.odoStart ?: old.odoStart, odoEnd = m.odoEnd ?: old.odoEnd,
            sLat = m.sLat ?: old.sLat, sLng = m.sLng ?: old.sLng, eLat = m.eLat ?: old.eLat, eLng = m.eLng ?: old.eLng,
        )
        metaFile.writeText(all.values.joinToString("") { it.toCsv() + "\n" })
    }

    /** Sets category and purpose of a drive (replaces, unlike [saveMeta]). */
    fun setTripPurpose(startMs: Long, category: Int, purpose: String) {
        val m = metas()[startMs] ?: TripMeta(startMs)
        val all = LinkedHashMap(metas())
        all[startMs] = m.copy(category = category, purpose = purpose)
        metaFile.writeText(all.values.joinToString("") { it.toCsv() + "\n" })
    }

    /** Looks up the addresses of start and end in the background. */
    private fun geocode(m: TripMeta) {
        if (m.sLat == null || m.eLat == null || !android.location.Geocoder.isPresent()) return
        Thread {
            try {
                val g = android.location.Geocoder(ctx, Locale.GERMANY)
                fun addr(lat: Double, lng: Double): String {
                    @Suppress("DEPRECATION")
                    val a = g.getFromLocation(lat, lng, 1)?.firstOrNull() ?: return ""
                    val street = listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ")
                    return listOf(street, a.locality ?: "").filter { it.isNotBlank() }.joinToString(", ")
                }
                val sa = addr(m.sLat, m.sLng!!)
                val ea = addr(m.eLat, m.eLng!!)
                main.post { saveMeta(TripMeta(m.startMs, startAddr = sa, endAddr = ea)) }
            } catch (e: Exception) {
                diag.add("Adresse nicht ermittelt: ${e.message}")
            }
        }.start()
    }

    fun routes(): List<RouteStats> = Routes.group(store.load(), metas())

    /** Loads your best drive on the route that usually starts here. */
    private fun loadGhost(start: Pair<Double, Double>) {
        val route = Routes.fromStart(routes(), start.first, start.second) ?: return
        val best = route.bestConsumption?.first ?: return
        val file = File(recorder.dir, Recordings.fileName(best.startMs))
        if (!file.exists()) return
        Thread {
            val g = GhostCurve(Recorder.read(file))
            if (g.totalKm < 1) return@Thread
            main.post {
                if (trip.active) {
                    ghost = g
                    ghostBestPer100 = best.avgPer100
                    diag.add("Gegner geladen: ${route.name}, ${String.format(Locale.US, "%.1f", g.totalKm)} km")
                }
            }
        }.start()
    }

    val hasGhost get() = ghost != null

    // ---------- Achievements ----------

    fun achievements(): Set<String> = prefs.getStringSet("achievements", emptySet()) ?: emptySet()

    private fun newAchievements(records: List<TripRecord>): List<Achievement> {
        val now = Achievements.unlocked(
            AchievementInput(records, bestPerf(PerfMode.ZERO_100), dtcHistory.lastSeenMs(), System.currentTimeMillis()),
        )
        val had = achievements()
        val fresh = now - had
        if (fresh.isEmpty()) return emptyList()
        prefs.edit().putStringSet("achievements", had + fresh).apply()
        return Achievements.ALL.filter { it.id in fresh }
    }

    // ---------- Greeting, tank assistant, trip end ----------

    private fun greeting() {
        val parts = ArrayList<String>()
        val v = battery.restV ?: lastLive?.sample?.voltage
        v?.let { parts += String.format(Locale.GERMANY, "Batterie %.1f Volt", it) }
        rangeKm()?.let { parts += "Reichweite ${(it / 10).toInt() * 10} Kilometer" }
        parts += String.format(Locale.GERMANY, "Super %.2f Euro", currentPrice())
        if (lastLive?.sample?.milOn == true) parts += "Motorkontrollleuchte ist an"
        speak("Gute Fahrt. " + parts.joinToString(", "), force = true)
    }

    private fun tankAssistant(range: Double) {
        val best = stations.firstOrNull { it.isOpen && it.price != null }
        val text = if (best != null) {
            String.format(
                Locale.GERMANY, "Noch etwa %d Kilometer. Günstig tanken: %s für %.2f Euro, %.1f Kilometer entfernt",
                range.toInt(), best.brand.ifBlank { best.name }, best.price, best.distKm,
            )
        } else {
            "Noch etwa ${range.toInt()} Kilometer Reichweite – bald tanken"
        }
        speak(text, force = true)
        notify(
            5, "tank", "Tank-Assistent", "Reichweite niedrig", text.replace("Kilometer", "km").replace(" Euro", " €"),
            best?.let { navigationIntent(it) },
        )
    }

    private fun notifyTripEnd(t: TripSummary) {
        val r = t.record
        val text = String.format(
            Locale.GERMANY, "%.1f km · %s · %.2f €%s",
            r.km, r.avgPer100?.let { String.format(Locale.GERMANY, "%.1f l/100 km", it) } ?: "–", r.cost,
            if (r.eco >= 0) " · Eco ${r.eco}" else "",
        )
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.putExtra("showSummary", true)
        notify(6, "trip", "Fahrt beendet", "Fahrt beendet", text + (t.comparison?.let { "\n$it" } ?: ""), open)
    }

    private fun notify(id: Int, channel: String, channelName: String, title: String, text: String, intent: Intent?) {
        if (channel == "trip") {
            if (telegram.sendTrips && !isDemo) telegram.send("🚗 $title\n$text")
        } else {
            telegramWarning("$title – $text")
        }
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(channel, channelName, NotificationManager.IMPORTANCE_DEFAULT))
        }
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, channel) else android.app.Notification.Builder(ctx)
        b.setSmallIcon(R.drawable.ic_fuel).setContentTitle(title).setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
        intent?.let {
            b.setContentIntent(PendingIntent.getActivity(ctx, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        try {
            nm.notify(id, b.build())
        } catch (e: SecurityException) {
            diag.add("Benachrichtigung nicht erlaubt")
        }
    }

    // ---------- Night mode ----------

    fun isNight(): Boolean = when (nightMode) {
        1 -> true
        2 -> false
        else -> {
            val now = System.currentTimeMillis()
            val fix = lastFix
            if (fix != null) Sun.isNight(fix.latitude, fix.longitude, now)
            else if (prefs.contains("lat")) Sun.isNight(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lng", 0f).toDouble(), now)
            else Calendar.getInstance().get(Calendar.HOUR_OF_DAY).let { it >= 20 || it < 6 }
        }
    }

    // ---------- Automatic backup ----------

    fun backupFolder(): Uri? = prefs.getString("backupTree", null)?.let { Uri.parse(it) }

    fun setBackupFolder(uri: Uri?) {
        prefs.edit().apply { if (uri == null) remove("backupTree") else putString("backupTree", uri.toString()) }.apply()
    }

    /** Creates a file in the chosen folder (e.g. Google Drive) and lets [write] fill it. */
    private fun writeToFolder(name: String, mime: String, write: (java.io.OutputStream) -> Unit) {
        val tree = backupFolder() ?: throw IllegalStateException("kein Ordner gewählt")
        val cr = ctx.contentResolver
        val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
            tree, android.provider.DocumentsContract.getTreeDocumentId(tree),
        )
        val doc = android.provider.DocumentsContract.createDocument(cr, parent, mime, name)
            ?: throw IllegalStateException("Datei nicht angelegt")
        cr.openOutputStream(doc)?.use(write) ?: throw IllegalStateException("nicht beschreibbar")
    }

    /** Save recording and diagnostic log of every trip to the folder. */
    var exportTrips: Boolean
        get() = prefs.getBoolean("exportTrips", true)
        set(v) = prefs.edit().putBoolean("exportTrips", v).apply()

    private fun diagHeader(): String {
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        return "OBD2 Board $version · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL} · " +
            "Profil ${PROFILES[profileIndex].name} · Faktor ${calc.calibration}\n\n"
    }

    /**
     * Copies the diagnostic log (and the recording, if any) into the backup folder.
     * Runs in the background; the result goes to the diagnostic log and to [done].
     */
    /** Writes the compact log from [fromMs] on (current and previous log file). Blocking. */
    private fun writeCompactLog(out: java.io.OutputStream, logFile: File?, fromMs: Long) {
        if (logFile == null || !logFile.exists()) {
            out.write(diag.snapshot().joinToString("\n").toByteArray())
            return
        }
        val old = File(logFile.path + ".1")
        val lines = (if (old.exists()) old.readLines() else emptyList()) + logFile.readLines()
        val w = out.bufferedWriter()
        DiagCompact.compact(lines.asSequence(), fromMs).forEach { w.write(it); w.write("\n") }
        w.flush()
    }

    fun exportTripFiles(recording: File?, startMs: Long, done: ((String?) -> Unit)? = null) {
        // Trip export: the trip plus 2 min before (connecting). By hand: the last 6 hours.
        val fromMs = if (done == null) startMs - 2 * 60_000 else System.currentTimeMillis() - 6 * 3_600_000L
        if (done == null && telegram.sendDiag && telegram.ready && !isDemo) {
            val f = diag.flush()
            val h = diagHeader()
            val n = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.GERMANY).format(java.util.Date(startMs))
            Thread {
                telegram.sendFile("diagnose_$n.txt", "Diagnose-Protokoll der Fahrt $n") { out ->
                    out.write(h.toByteArray())
                    writeCompactLog(out, f, fromMs)
                }
            }.start()
        }
        if (backupFolder() == null) {
            done?.invoke("Kein Ordner gewählt (⚙ → Automatische Sicherung)")
            return
        }
        if (done == null && !exportTrips) return
        val logFile = diag.flush()
        val header = diagHeader()
        val name = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.GERMANY).format(java.util.Date(startMs))
        Thread {
            val error = try {
                writeToFolder("diagnose_$name.txt", "text/plain") { out ->
                    out.write(header.toByteArray())
                    writeCompactLog(out, logFile, fromMs)
                }
                if (recording != null && recording.exists() && recording.length() > 0) {
                    writeToFolder("fahrt_$name.csv", "text/csv") { out -> recording.inputStream().use { it.copyTo(out) } }
                }
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            diag.add(if (error == null) "In Ordner gespeichert: Fahrt $name" else "Speichern in Ordner fehlgeschlagen: $error")
            done?.let { cb -> main.post { cb(error) } }
        }.start()
    }

    /**
     * Writes a backup into the chosen folder, at most once a day. Runs in the background:
     * writing to Google Drive can take seconds and must not freeze the screen.
     * [done] gets the error text (null = ok) on the main thread.
     */
    fun autoBackup(force: Boolean = false, done: ((String?) -> Unit)? = null) {
        if (backupFolder() == null) {
            done?.invoke("Kein Ordner gewählt")
            return
        }
        val today = PriceHistory.epochDay(System.currentTimeMillis())
        if (!force && prefs.getLong("backupDay", -1) == today) return
        val content = exportBackup()
        Thread {
            val error = try {
                val name = "obd2-board-sicherung-" + java.text.SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY).format(java.util.Date()) + ".json"
                writeToFolder(name, "application/json") { it.write(content.toByteArray()) }
                prefs.edit().putLong("backupDay", today).putLong("backupLastMs", System.currentTimeMillis()).apply()
                diag.add("Automatische Sicherung: $name")
                null
            } catch (e: Exception) {
                diag.add("Automatische Sicherung fehlgeschlagen: ${e.message}")
                e.message ?: e.javaClass.simpleName
            }
            done?.let { cb -> main.post { cb(error) } }
        }.start()
    }

    private var fallbackCache: Pair<Long, Double>? = null

    /** Range in km; the logbook average is cached for a minute (read from file). */
    fun rangeKm(): Double? {
        val now = System.currentTimeMillis()
        val fb = fallbackCache?.takeIf { now - it.first in 0..60_000 }?.second ?: run {
            val s = TripStats.summarize(store.load())
            FuelTank.fallback(s.km, s.liters).also { fallbackCache = now to it }
        }
        return tank.rangeKm(fb)
    }

    /** Fuel gauge estimate when the tank was not filled up to full. */
    fun setTankLevel(fraction: Double) {
        tank.setLevel(fraction)
        saveState()
        listeners.forEach { it.onTripChanged() }
    }

    fun setTankRest(liters: Double) {
        tank.setRestLiters(liters)
        saveState()
        listeners.forEach { it.onTripChanged() }
    }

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
    private fun speak(text: String, force: Boolean = false) {
        if (!voice && !force) return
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
        telegramWarning("Sprit günstig: $text")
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

    private var keyFileTriedMs = 0L

    /**
     * Reads the Tankerkönig key from a file "tankerkoenig…" (txt, rtf, anything) in the backup
     * folder, so it never has to be typed on the car screen. Runs in the background; [done] gets
     * a short message on the main thread.
     */
    /** Reads the first file in the backup folder whose name [matches]: (file name, text) or null. Blocking. */
    /** File names seen in the folder at the last search (for the "not found" message). */
    @Volatile private var folderNames: List<String> = emptyList()

    private fun notFound(what: String): String {
        val names = folderNames
        return "Keine Datei „$what…“ im Ordner gefunden. " + if (names.isEmpty()) "Die App sieht den Ordner leer – " +
            "Drive auf der OttoScreen öffnen, kurz warten (Internet nötig) und nochmal versuchen, " +
            "oder ⚙ → Sicherung → anderen Ordner wählen und „Obd“ neu auswählen."
        else "Die App sieht: ${names.take(12).joinToString(", ")}"
    }

    private fun readFolderFile(matches: (String) -> Boolean): Pair<String, String>? {
        folderNames = emptyList()
        val tree = backupFolder() ?: throw IllegalStateException("Erst unter „Automatische Sicherung“ einen Ordner wählen.")
        val cr = ctx.contentResolver
        val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, android.provider.DocumentsContract.getTreeDocumentId(tree),
        )
        cr.query(
            children,
            arrayOf(
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null, null, null,
        )?.use { c ->
            val seen = ArrayList<String>()
            folderNames = seen
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                seen += name
                if (!matches(name.trim())) continue
                val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                val text = cr.openInputStream(doc)?.use { String(it.readBytes().take(65536).toByteArray(), Charsets.ISO_8859_1) }
                    ?: continue
                return Pair(name, text)
            }
        }
        return null
    }

    /**
     * Reads the Tankerkönig key from a file "tankerkoenig…" (txt, rtf, anything) in the backup
     * folder, so it never has to be typed on the car screen. Runs in the background; [done] gets
     * a short message on the main thread.
     */
    fun loadKeyFromFolder(done: ((String) -> Unit)? = null) {
        Thread {
            val msg = try {
                val f = readFolderFile(ApiKeyFile::matches)
                val key = f?.let { ApiKeyFile.extract(it.second) }
                when {
                    f == null -> notFound("tankerkoenig")
                    key == null -> "In „${f.first}“ steht kein gültiger Schlüssel (Form xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx)."
                    else -> {
                        main.post {
                            apiKey = key
                            autoPrice = true
                            saveSettings()
                            refreshPrice()
                        }
                        diag.add("Tankerkönig-Schlüssel aus „${f.first}“ übernommen (${ApiKeyFile.masked(key)})")
                        "Schlüssel ${ApiKeyFile.masked(key)} aus „${f.first}“ übernommen."
                    }
                }
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (done != null) main.post { done(msg) } else if (!msg.contains("übernommen")) diag.add("Schlüssel aus Ordner: $msg")
        }.start()
    }

    // ---------- Telegram ----------

    val telegram = Telegram(prefs, ctx.filesDir, diag)
    private val warnedAt = HashMap<String, Long>()

    /** Reads the bot token from a file "telegram…" in the backup folder, then finds the chat. */
    fun loadTelegramFromFolder(done: (String) -> Unit) {
        Thread {
            val msg = try {
                val f = readFolderFile(BotTokenFile::matches)
                val token = f?.let { BotTokenFile.extract(it.second) }
                when {
                    f == null -> notFound("telegram")
                    token == null -> "In „${f.first}“ steht kein Bot-Token (Form 123456789:AA…)."
                    else -> {
                        telegram.token = token
                        diag.add("Telegram-Token aus „${f.first}“ übernommen (${BotTokenFile.masked(token)})")
                        "Bot-Token ${BotTokenFile.masked(token)} übernommen. " + connectTelegramBlocking()
                    }
                }
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            main.post { done(msg) }
        }.start()
    }

    private fun connectTelegramBlocking(): String = try {
        val name = telegram.detectChat()
        telegram.enabled = true
        telegram.send("✅ OBD2 Board ist verbunden. Hier kommen ab jetzt Fahrten und Warnungen an.")
        "Chat mit $name verbunden – Testnachricht geschickt."
    } catch (e: Exception) {
        "Chat noch nicht gefunden: ${e.message}"
    }

    /** Finds the chat after the user wrote /start to the bot. */
    fun connectTelegram(done: (String) -> Unit) {
        Thread {
            val msg = if (telegram.token.isBlank()) "Erst den Bot-Token eintragen oder aus dem Ordner laden." else connectTelegramBlocking()
            main.post { done(msg) }
        }.start()
    }

    private var setupServer: SetupServer? = null

    /**
     * Starts the phone setup page (opened via QR code). Returns its address, or null without
     * WLAN. [event] gets short messages on the main thread (key taken over, chat connected…).
     */
    fun startPhoneSetup(event: (String) -> Unit): String? {
        stopPhoneSetup()
        val srv = SetupServer { tg, key -> phoneSetup(tg, key) { msg -> main.post { event(msg) } } }
        val url = try { srv.start() } catch (e: Exception) { diag.add("Einrichtungsseite: ${e.message}"); null }
        if (url != null) setupServer = srv
        return url
    }

    fun stopPhoneSetup() {
        setupServer?.stop()
        setupServer = null
    }

    /** Runs on the server thread; returns the HTML message for the phone. */
    private fun phoneSetup(tg: String?, key: String?, event: (String) -> Unit): String {
        val parts = ArrayList<String>()
        if (key != null) {
            main.post {
                apiKey = key
                autoPrice = true
                saveSettings()
                refreshPrice()
            }
            diag.add("Tankerkönig-Schlüssel vom Handy übernommen (${ApiKeyFile.masked(key)})")
            event("Tankerkönig-Schlüssel ${ApiKeyFile.masked(key)} übernommen")
            parts += "✅ Tankerkönig-Schlüssel ${ApiKeyFile.masked(key)} übernommen."
        }
        if (tg != null) {
            telegram.token = tg
            diag.add("Telegram-Token vom Handy übernommen (${BotTokenFile.masked(tg)})")
            val user = telegram.botUsername()
            if (user == null) {
                parts += "⚠️ Bot-Token gespeichert, aber Telegram hat nicht geantwortet. Hat die OttoScreen Internet? " +
                    "Sonst später in der App ⚙ → „Chat verbinden“."
            } else {
                parts += "✅ Bot @$user gespeichert.<br><br>Jetzt <a href=\"https://t.me/$user?start=obd\"><b>den Bot in Telegram öffnen</b></a> " +
                    "und auf <b>Starten</b> tippen. Die OttoScreen verbindet sich dann von selbst und schickt eine Testnachricht."
                event("Bot @$user gespeichert – jetzt in Telegram auf Starten tippen")
                Thread {
                    repeat(36) {
                        if (telegram.chatId.isNotBlank() && telegram.enabled) return@Thread
                        Thread.sleep(5000)
                        val msg = connectTelegramBlocking()
                        if (msg.startsWith("Chat mit")) {
                            event(msg)
                            return@Thread
                        }
                    }
                }.start()
            }
        }
        if (parts.isEmpty()) {
            parts += "Nichts Gültiges erkannt. Bot-Token sehen so aus: 123456789:AA… · Tankerkönig-Schlüssel: xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"
        }
        return parts.joinToString("<br><br>")
    }

    /** A warning to Telegram, the same text at most every 30 minutes. */
    private fun telegramWarning(text: String) {
        if (!telegram.sendWarnings || isDemo) return
        val now = System.currentTimeMillis()
        if ((warnedAt[text] ?: 0L) > now - 30 * 60_000) return
        warnedAt[text] = now
        telegram.send("⚠️ ${PROFILES[profileIndex].name}: $text")
    }

    /** Fetches the stations nearby (also without automatic price, if a key is set). */
    fun refreshPrice() {
        // Retried every refresh while no key is set: offline, Drive cannot list the folder.
        if (apiKey.isBlank() && backupFolder() != null && System.currentTimeMillis() - keyFileTriedMs > 30 * 60_000) {
            keyFileTriedMs = System.currentTimeMillis()
            diag.add("Suche Tankerkönig-Schlüssel im Ordner …")
            loadKeyFromFolder()
        }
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

/** Parts whose replacement makes the app forget its old measurements. */
enum class ReplacedPart(val label: String, val prefKeys: List<String>) {
    COOLANT_SENSOR("Temperaturgeber (G62)", listOf("checkG62", "checkThermo", "checkFan")),
    THERMOSTAT("Thermostat", listOf("checkThermo", "checkG62", "checkFan")),
    BATTERY("Batterie", listOf("checkBatt")),
    LAMBDA("Lambdasonde", listOf("checkLambda")),
    IGNITION("Zündkerzen / Zündspule", listOf("misfire", "checkIdle")),
}

